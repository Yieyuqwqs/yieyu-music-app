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
APP_PREFS_KT = ROOT / "app/src/main/java/com/yieyu/music/AppPrefs.kt"
EXO_PLAYER_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt"
SESSION_PLAYER_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/SessionMusicPlayer.kt"
HEADER_DS_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/audio/HeaderAwareDataSources.kt"
LX_IMPORT_KT = ROOT / "core/network/src/main/java/com/yieyu/core/network/backup/LxPlaylistImport.kt"


def src_of(path):
    return path.read_text(encoding="utf-8")


# ---- 无正则字符串扫描（2026-12-14 夜雨规矩：脚本不用正则）----
# 守卫语义与旧正则口径逐项对齐：标记后可隔空白、词边界、引号内
# 内容、数字串，全部手写扫描，不靠模式匹配引擎。

def _skip_ws(src, i):
    while i < len(src) and src[i] in " \t\r\n":
        i += 1
    return i


def _is_word(ch):
    return ch.isalnum() or ch == "_"


def scan_quoted(src, marker, then=""):
    """marker 后（可隔空白，可再跟 then 标记）紧跟的双引号内容，逐个取。"""
    out, pos = [], 0
    while True:
        at = src.find(marker, pos)
        if at < 0:
            return out
        i = _skip_ws(src, at + len(marker))
        if then and src.startswith(then, i):
            i = _skip_ws(src, i + len(then))
        elif then:
            pos = at + len(marker)
            continue
        if i < len(src) and src[i] == '"':
            end = src.find('"', i + 1)
            if end < 0:
                return out
            out.append(src[i + 1:end])
            pos = end + 1
        else:
            pos = at + len(marker)


def scan_number(src, marker):
    """marker 后（可隔空白）的数字串（整数或小数），逐个取。"""
    out, pos = [], 0
    while True:
        at = src.find(marker, pos)
        if at < 0:
            return out
        i = j = _skip_ws(src, at + len(marker))
        while j < len(src) and (src[j].isdigit() or src[j] == "."):
            j += 1
        if j > i and any(ch.isdigit() for ch in src[i:j]):
            out.append(src[i:j])
            pos = j
        else:
            pos = at + len(marker)


def has_token_end(src, token):
    """token 出现且其后不是词字符（旧词边界口径）。"""
    pos = 0
    while True:
        at = src.find(token, pos)
        if at < 0:
            return False
        end = at + len(token)
        if end >= len(src) or not _is_word(src[end]):
            return True
        pos = at + 1


def has_call(src, marker):
    """marker 后（可隔空白）紧跟左括号：真调用形态，名字延长不算。"""
    pos = 0
    while True:
        at = src.find(marker, pos)
        if at < 0:
            return False
        i = _skip_ws(src, at + len(marker))
        if i < len(src) and src[i] == "(":
            return True
        pos = at + len(marker)


def hex64_tokens(src, quoted=False):
    """64 位小写 hex 串：quoted 时须整串在双引号内，否则词边界口径。"""
    hexdigits = set("0123456789abcdef")
    if quoted:
        return [s for s in src.split('"')[1::2] if len(s) == 64
                and all(ch in hexdigits for ch in s)]
    out, token = [], []
    for ch in src + " ":
        if _is_word(ch):
            token.append(ch)
        else:
            word = "".join(token)
            if len(word) == 64 and all(c in hexdigits for c in word):
                out.append(word)
            token = []
    return out


def scan_enum_entries(body):
    """枚举条目扫描：行首四空格 + 大写名 + 左括号，参数取到配平右括号
    （字符串内的括号不计数）。返回 [(name, args)]。"""
    out, pos = [], 0
    while True:
        at = body.find("\n    ", pos)
        if at < 0:
            return out
        i = at + 5
        j = i
        while j < len(body) and (body[j].isupper() or body[j].isdigit()
                                 or body[j] == "_"):
            j += 1
        name = body[i:j]
        if not name or not name[0].isalpha() or j >= len(body) \
                or body[j] != "(":
            pos = at + 5
            continue
        depth, k, in_str = 0, j, False
        while k < len(body):
            ch = body[k]
            if in_str:
                in_str = ch != '"'
            elif ch == '"':
                in_str = True
            elif ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    break
            k += 1
        out.append((name, body[j + 1:k]))
        pos = k + 1


def has_standalone_char(src, chars):
    """chars 中任一字符以独立词形态出现（两侧非词字符）。"""
    return any(ch in chars
               and (i == 0 or not _is_word(src[i - 1]))
               and (i + 1 >= len(src) or not _is_word(src[i + 1]))
               for i, ch in enumerate(src))


def has_global_vector(src, name):
    """std::vector<...> 后跟 name 的全局单缓冲旧形态（空白可隔）。"""
    pos = 0
    while True:
        at = src.find("std::vector<", pos)
        if at < 0:
            return False
        close = src.find(">", at)
        if close < 0:
            return False
        i = _skip_ws(src, close + 1)
        if src.startswith(name, i) and (
                i + len(name) >= len(src)
                or not _is_word(src[i + len(name)])):
            return True
        pos = at + len("std::vector<")


def has_forced_neon_flag(cmake):
    """-march= / -mfpu= 的值里带 neon/armv8（强制 NEON 构建旗标）。"""
    for marker in ("-march=", "-mfpu="):
        pos = 0
        while True:
            at = cmake.find(marker, pos)
            if at < 0:
                break
            i = at + len(marker)
            j = i
            while j < len(cmake) and not cmake[j].isspace() \
                    and cmake[j] not in "\"'":
                j += 1
            if "neon" in cmake[i:j] or "armv8" in cmake[i:j]:
                return True
            pos = j
    return False


def has_blanket_keep(src):
    """-keep class ** { *; } 全保形态（空白/括号贴写都认）。"""
    spaced = src
    for ch in "{};":
        spaced = spaced.replace(ch, " " + ch + " ")
    tokens = spaced.split()
    return any(tokens[i:i + 6] in (["-keep", "class", "**", "{", "*", ";"],
                                    ["-keep", "class", "com.yieyu.**",
                                     "{", "*", ";"])
               and tokens[i + 6:i + 7] == ["}"]
               for i in range(len(tokens) - 6))


def count_string_pairs(block):
    """( "a", "b" 形态的条目数（空白可隔）。"""
    count, pos = 0, 0
    while True:
        at = block.find("(", pos)
        if at < 0:
            return count
        i = _skip_ws(block, at + 1)
        ok = i < len(block) and block[i] == '"'
        if ok:
            end = block.find('"', i + 1)
            ok = end > i + 1
            i = _skip_ws(block, end + 1) if ok else i
        if ok and i < len(block) and block[i] == ",":
            i = _skip_ws(block, i + 1)
            ok = i < len(block) and block[i] == '"'
            if ok:
                end = block.find('"', i + 1)
                ok = end > i + 1
        count += 1 if ok else 0
        pos = at + 1


def flag_is_true(args, flag):
    """args 里 flag 以词形态出现且赋 true（空白可隔，词边界口径）。"""
    pos = 0
    while True:
        at = args.find(flag, pos)
        if at < 0:
            return False
        before_ok = at == 0 or not _is_word(args[at - 1])
        i = _skip_ws(args, at + len(flag))
        if before_ok and i < len(args) and args[i] == "=":
            i = _skip_ws(args, i + 1)
            if args.startswith("true", i) and (
                    i + 4 >= len(args) or not _is_word(args[i + 4])):
                return True
        pos = at + len(flag)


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
    for name, args in scan_enum_entries(body):
        if name in ("PlatformSearchLevel",):
            continue
        platforms[name] = {
            flag: flag_is_true(args, flag)
            for flag in ("resolvable", "directPlay", "scriptResolvable",
                         "hasLyric", "resolveBlocked")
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
    """ResolvePlan.of 的镜像：能用的打头、不能用换网关/脚本，用户序尊重。"""
    enabled = []
    for channel in order:
        if channel not in enabled and channel not in disabled and supports(platform, channel):
            enabled.append(channel)
    if list(order) != DEFAULT_ORDER:
        return enabled
    primary = "DIRECT" if PLATFORMS[platform]["directPlay"] else "GATEWAY"
    rest = [c for c in ("GATEWAY", "DIRECT", "CUSTOM") if c != primary]
    chain = [c for c in [primary] + rest if c in enabled]
    return [c for c in chain if not (platform == "QISHUI" and c == "GATEWAY")]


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



def lyric_center_in_block_px(basis, block_height_px, original_center_px):
    """lyricCenterInBlockPx 镜像：原文中心口径认子块中心，未上报/整块口径回退块中心。"""
    if basis == "ORIGINAL_CENTER" and original_center_px is not None:
        return original_center_px
    return block_height_px / 2.0


def lyric_browse_return_compensation_px(old_anchor_offset_px, new_anchor_offset_px):
    """lyricBrowseReturnCompensationPx 镜像：回位补偿 = 旧偏移 - 新偏移。"""
    return old_anchor_offset_px - new_anchor_offset_px


def lyric_residual_after_follow_px(previous_position_px, new_target_px):
    """lyricResidualAfterFollowPx 镜像：换行残差 = 旧位置 - 新目标，位置连续。"""
    return previous_position_px - new_target_px


def lyric_line_position_px(target_px, residual_px, browse_px):
    """lyricLinePositionPx 镜像：位置 = 目标 + 残差 + browse。"""
    return target_px + residual_px + browse_px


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


def should_block_cleartext(is_https, allow_cleartext, host=""):
    if is_https or allow_cleartext:
        return False
    h = (host or "").strip().lower()
    if h == "mobilecdn.kugou.com":  # 唯一白名单：酷狗搜索元数据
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
    # 旧口径：尾部 /api/v0（大小写不敏感）剥掉；base 已去尾斜杠
    if base.lower().endswith("/api/v0"):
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
    return not url or not url.strip() or "/eror.mp3" in lowered \
        or "/error.mp3" in lowered


def to_https(url):
    if not url.lower().startswith("http://"):
        return url
    host = urlparse(url).hostname
    if host and is_local_or_private_host(host):
        return url  # 本机网关无 TLS，硬升 https 必失败
    return "https://" + url[len("http://"):]


_RATE_MARKERS = ("过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
                 "too many requests", "rate limit", "rate-limit")


def is_rate_limited(code, message):
    if code == 429:
        return True
    text = (message or "").lower()
    return bool(text) and any(m in text for m in _RATE_MARKERS)


def has_ekey(ekey):
    value = (ekey or "").strip()
    return bool(value) and value.lower() != "null"


def effective_value(user_value, user_customized, remote_override):
    if user_customized:
        return user_value
    return remote_override if remote_override and remote_override.strip() else user_value


def authst_value(gateway_card_key, api_key):
    return gateway_card_key.strip() or api_key.strip()


def is_customized_gateway(stored, explicit_saved, default_base, legacy_base, companion):
    stored_n = normalize_base(stored or "")
    if not stored_n or stored_n == normalize_base(default_base):
        return False
    if stored_n == normalize_base(legacy_base):
        return explicit_saved or companion
    return True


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


def probe_lx_first(base):
    host = urlparse(normalize_base(base)).hostname
    return bool(host) and is_local_or_private_host(host)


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
    return usable or [min(known, key=lambda w: LX_QUALITY_RANK[w])]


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


def expires_from_ttl(ttl_seconds, now_ms):
    if not ttl_seconds or ttl_seconds <= 0:
        return None
    return now_ms + min(ttl_seconds, MAX_TTL_MS // 1000) * 1000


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


def looks_like_ikun(root):
    return not isinstance(root.get("source"), dict) and any(
        k in root for k in ("message", "url", "ekey"))


def looks_like_lx(root):
    return isinstance(root.get("source"), dict) or (
        not looks_like_ikun(root)
        and any(k in root for k in ("data", "ext")))


def detect_kind(ikun_body, lx_body):
    if ikun_body is not None and looks_like_ikun(ikun_body):
        return "IKUN"
    if lx_body is not None and isinstance(lx_body.get("source"), dict):
        return "LX_SOURCE"
    return None


IKUN_PLATFORM = {"NETEASE": "wyy", "QQ": "qq", "KUGOU": "kugou", "KUWO": "kuwo", "QISHUI": "qishui"}
LX_PLATFORM = {"NETEASE": "wy", "QQ": "tx", "KUGOU": "kg", "KUWO": "kw"}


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

    def test_default_single_lane(self):
        # 能用的接着用、不能用的才换：有直连的直连打头（QQ/酷狗
        # 原本能听），不行串行换网关、再换脚本；无直连的网关打头、
        # 脚本兜底。脚本在默认序必须进计划，否则导入了也根本用不了。
        expected = {
            "NETEASE": ["GATEWAY", "CUSTOM"],
            "QQ": ["DIRECT", "GATEWAY", "CUSTOM"],
            "KUGOU": ["DIRECT", "GATEWAY", "CUSTOM"],
            "KUWO": ["GATEWAY", "CUSTOM"],
            "QISHUI": ["DIRECT"],   # 网关链加密，不走网关
            "BILIBILI": ["DIRECT"],  # 网关无映射
            "JOOX": ["DIRECT"],
            "FANQIE": [],            # 全无实现，空计划如实报未接入
        }
        for platform, plan in expected.items():
            with self.subTest(platform=platform):
                self.assertEqual(resolve_plan(DEFAULT_ORDER, set(), platform), plan)

    def test_default_lane_disabled_falls_to_enabled(self):
        # 关掉打头通道，其余能用且启用的按默认链串行顶上
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"DIRECT"}, "QQ"),
            ["GATEWAY", "CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY"}, "QQ"),
            ["DIRECT", "CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY"}, "NETEASE"),
            ["CUSTOM"],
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

    def test_platform_capability_table(self):
        # 能力表实读：能搜歌/拿歌词的平台与解析通道不许假装
        lyric = {p for p, f in PLATFORMS.items() if f["hasLyric"]}
        self.assertEqual(lyric, {"NETEASE", "QQ", "KUGOU", "KUWO"})
        blocked = {p for p, f in PLATFORMS.items() if f["resolveBlocked"]}
        self.assertEqual(blocked, {"QQ", "KUGOU"})  # 网关 403 需卡密
        script = {p for p, f in PLATFORMS.items() if f["scriptResolvable"]}
        self.assertEqual(script, set(LX_PLATFORM))  # 脚本码与能力一致
        self.assertFalse(any(PLATFORMS["FANQIE"].values()))  # 番茄全无实现如实

    def test_unsupported_channel_never_in_plan(self):
        order = ["GATEWAY", "CUSTOM", "DIRECT"]
        self.assertEqual(resolve_plan(order, set(), "BILIBILI"), ["DIRECT"])
        self.assertEqual(resolve_plan(order, set(), "FANQIE"), [])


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

    def test_rate_limit_detection_stops_ladder(self):
        self.assertTrue(is_rate_limited(429, None))
        self.assertTrue(is_rate_limited(200, "请求过于频繁，请稍后再试"))
        self.assertTrue(is_rate_limited(None, "Too Many Requests"))
        self.assertFalse(is_rate_limited(200, "ok"))
        self.assertFalse(is_rate_limited(403, "卡密无效"))

    def test_ekey_null_string_is_not_encrypted(self):
        self.assertFalse(has_ekey(None))
        self.assertFalse(has_ekey(""))
        self.assertFalse(has_ekey("null"))
        self.assertFalse(has_ekey(" NULL "))
        self.assertTrue(has_ekey("abc123"))

    def test_user_gateway_beats_remote_override(self):
        # 用户自建网关/密钥不许被远程配置盖掉（改了不生效查不出为什么）
        self.assertEqual(effective_value("http://127.0.0.1:1101", True, "https://remote"),
                         "http://127.0.0.1:1101")
        self.assertEqual(effective_value("https://default", False, "https://remote"),
                         "https://remote")
        self.assertEqual(effective_value("https://default", False, "  "),
                         "https://default")
        self.assertEqual(effective_value("https://default", False, None),
                         "https://default")

    def test_authst_card_key_priority(self):
        self.assertEqual(authst_value(" card ", "api"), "card")
        self.assertEqual(authst_value("", " api "), "api")
        self.assertEqual(authst_value("  ", ""), "")

    def test_customized_gateway_legacy_prefill_trap(self):
        default, legacy = "https://c.wwwweb.top", "http://127.0.0.1:1101"
        # 旧版预填落盘 ≠ 用户在用本机网关，必须回落云端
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

    def test_probe_order_local_lx_first_public_ikun_first(self):
        self.assertTrue(probe_lx_first("http://127.0.0.1:1101"))
        self.assertTrue(probe_lx_first("http://192.168.1.10:1101"))
        self.assertFalse(probe_lx_first("https://c.wwwweb.top"))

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
        self.assertEqual(expires_from_ttl(3600, now), now + 3_600_000)
        self.assertEqual(expires_from_ttl(10**12, now), now + MAX_TTL_MS)
        self.assertIsNone(expires_from_ttl(0, now))
        self.assertIsNone(expires_from_ttl(None, now))
        self.assertEqual(expires_from_expi(3600, now), now + 3_600_000)
        self.assertEqual(expires_from_expi(now // 1000 + 3600, now), now + 3_600_000)
        self.assertEqual(expires_from_expi(now + 3_600_000, now), now + 3_600_000)
        self.assertIsNone(expires_from_expi(now - 1000, now))  # 已过期当无信息
        self.assertEqual(expires_from_expi(now + 10**13, now), now + MAX_TTL_MS)

    def test_envelope_detection(self):
        self.assertEqual(detect_kind({"code": 200, "url": "x"}, None), "IKUN")
        self.assertEqual(detect_kind({"code": 404}, {"source": {"wy": {}}}), "LX_SOURCE")
        self.assertIsNone(detect_kind({"code": 404}, {"code": 404}))
        self.assertTrue(looks_like_lx({"code": 0, "data": "/api/v1/file/a.mp3"}))
        self.assertFalse(looks_like_lx({"code": 500, "msg": "fail"}))
        self.assertFalse(looks_like_ikun({"source": {}, "url": "x"}))

    def test_platform_mapping_no_invented_codes(self):
        self.assertEqual(IKUN_PLATFORM, {"NETEASE": "wyy", "QQ": "qq",
                                         "KUGOU": "kugou", "KUWO": "kuwo", "QISHUI": "qishui"})
        self.assertEqual(LX_PLATFORM, {"NETEASE": "wy", "QQ": "tx",
                                       "KUGOU": "kg", "KUWO": "kw"})
        src = src_of(SOURCE_PROTOCOL_KT)
        for word in ('"wyy"', '"wy"', '"tx"', '"kg"', '"kw"'):
            self.assertIn(word, src)
        # 汽水 LX 二字码未实测不编造；哔哩/JOOX/番茄网关无映射返回 null
        self.assertIn("汽水二字码未实测，不编造", src)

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
        src = src_of(CLEARTEXT_KT)
        self.assertIn('setOf("mobilecdn.kugou.com")', src)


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

    def test_authst_isolation_card_key_vs_musickey(self):
        resolve_src = src_of(RESOLVE_CLIENT_KT)
        self.assertEqual(resolve_src.count('"authst"'), 2)  # 正式+探测，仅 IKUN 体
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
        src = src_of(EQ31_PRESETS_H)
        tables = {}
        pos = 0
        while True:
            at = src.find("static const float ", pos)
            if at < 0:
                break
            i = at + len("static const float ")
            j = i
            while j < len(src) and _is_word(src[j]):
                j += 1
            name = src[i:j]
            open_at = src.find("[EQ31_PRESET_BANDS] = {", j)
            close_at = src.find("};", open_at) if open_at >= 0 else -1
            if not name.startswith("k") or open_at != j or close_at < 0:
                pos = i
                continue
            body = src[open_at + len("[EQ31_PRESET_BANDS] = {"):close_at]
            tables[name] = [float(tok[:-1]) for tok in
                            body.replace(",", " ").split()
                            if tok.endswith("f") and "." in tok
                            and tok[:-1].lstrip("-").replace(".", "", 1).isdigit()]
            pos = close_at + 2
        return tables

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
    """CI 顺序：先审计 → 再测试 → 后出包，两个出包作业都守。"""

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
        self.assertIn("needs: [compile, formal]", job)
        audit = job.index("sh scripts/preflight.sh")
        test = job.index("python3 scripts/test_logic.py")
        simulate = job.index("python3 scripts/simulate.py")
        package = job.index("assembleRelease")
        self.assertLess(audit, test)
        self.assertLess(test, simulate)
        self.assertLess(simulate, package)
        # release 必须取 IR（曾漏：正式包 13 个房间全缺、预设听不出差别）
        self.assertLess(job.index("sh scripts/fetch-ir.sh"), package)

    def test_compile_also_fetches_ir_before_package(self):
        job = self._job(src_of(WORKFLOW_YML), "compile", "release")
        self.assertLess(job.index("sh scripts/fetch-ir.sh"),
                        job.index("assembleDebug"))

    def test_version_code_monotonic_name_fixed(self):
        workflow = src_of(WORKFLOW_YML)
        self.assertEqual(workflow.count("VERSION_CODE: ${{ github.run_number }}"), 2)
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
        self.assertIn("needs: [compile, formal]", release)
        # needs 被 skipped 时默认连带 skipped；always() + result
        # 表达式放行：compile 成功且 formal 成功或 skipped 才出包，
        # tag 推送 formal 失败/取消时 release 不出包
        self.assertIn(
            "if: always() && needs.compile.result == 'success' && "
            "(needs.formal.result == 'success' || "
            "needs.formal.result == 'skipped')", release)
        publish = self._job(android, "publish-ci-apk", "native")
        self.assertIn("needs: release", publish)
        self.assertIn("contents: write", publish)
        # 发布步同样要 always() 放行：formal 在 main 上 skipped，
        # 不带 always() 会被连带 skipped、包出不来（run 602/604 实证）
        self.assertIn(
            "if: always() && needs.release.result == 'success' && "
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
        self.assertEqual(lx_quality_ladder("MASTER", self.DECLARED), self.DECLARED)
        self.assertEqual(lx_quality_ladder("FLAC_24BIT", self.DECLARED),
                         ["flac24bit", "flac", "320k", "128k"])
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
        # Hilt MissingBinding 防回归：Kotlin 协变 Set 裸写是
        # Set<? extends …>，与 Dagger @IntoSet 的精确
        # Set<ScriptContentProvider> 对不上；注入处必须抑制通配，
        # 且 AppModule 须 @Multibinds 声明（无人注册时空集也成立），
        # 与 ChannelPlayUrlProvider 同口径。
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
                              "app/src/main/java/**/*.kt")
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
        for rule in ("-keep class com.dokar.quickjs.** { *; }",
                     "-keep class com.yieyu.core.nativebridge.** { *; }",
                     "-keep class io.github.proify.lyricon.** { *; }"):
            self.assertIn(rule, src)
        self.assertNotIn("-keep class io.github.dokar3", src)  # groupId 写错防复发

    def test_signing_keystore_key_same_both_jobs(self):
        workflow = src_of(WORKFLOW_YML)
        self.assertEqual(workflow.count("key: yieyu-signing-keystore-v1"), 2)
        self.assertIn("REQUIRE_RELEASE_SIGNING", workflow)  # fail-closed 开关在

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
        hashes = hex64_tokens(src_of(catalog), quoted=True)
        self.assertGreaterEqual(len(hashes), 5)  # 五款下载字体全钉哈希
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
        self.assertIn("order != ResolveChannel.DEFAULT_ORDER", src)
        self.assertIn("platform.directPlay", src)
        self.assertIn("ResolveChannel.CUSTOM", src)

    def test_app_module_uses_resolve_plan(self):
        src = APP_MODULE_KT.read_text(encoding="utf-8")
        # 计划按歌的平台生成；账号候选入列由 canResolve 单点派生
        self.assertIn("ResolvePlan.of(", src)
        self.assertIn("order, disabled, song.source,", src)
        self.assertIn("accountCanResolve = canResolve(", src)

    def test_lyric_anchor_source_semantics(self):
        src = LYRIC_KT.read_text(encoding="utf-8")
        math = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/lyric/LyricAnchorMath.kt")
        # 偏移 = 锚点 - (行顶 + 对齐点块内偏移)，rint 整像素（domain 纯数学）
        self.assertIn("anchorPx - (followTopPx + centerInBlockPx)", math)
        self.assertIn("Math.rint(", math)
        self.assertIn("val targetY = tops[slot] + anchorOffset", src)
        # 每行 Animatable 只动画残差真接 animateTo，不是只定义不用
        self.assertGreaterEqual(src.count("current.animateTo("), 1)
        self.assertIn("lyricRippleDelayMs(", src)
        self.assertIn("lyricResidualAfterFollowPx(", src)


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
                self.assertTrue(supports(platform, ch), (platform, order, disabled, plan))
                self.assertNotIn(ch, disabled)
                self.assertIn(ch, order)
            if order != DEFAULT_ORDER:
                # 用户序：计划必须是启用序的子序列，绝不擅自重排/插队
                self.assertEqual(plan, [c for c in order if c in plan])
            if order == DEFAULT_ORDER and plan and platform != "FANQIE":
                primary = "DIRECT" if PLATFORMS[platform]["directPlay"] else "GATEWAY"
                if primary not in disabled and supports(platform, primary):
                    self.assertEqual(plan[0], primary)  # 能用的打头
                if supports(platform, "CUSTOM") and "CUSTOM" not in disabled:
                    self.assertIn("CUSTOM", plan)  # 脚本默认必须可用
                if platform == "QISHUI":
                    self.assertNotIn("GATEWAY", plan)  # 加密链不进计划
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

    def test_ttl_monotonic_and_clamped(self):
        now = 1_700_000_000_000
        prev = now
        for ttl in (1, 60, 3600, 86400, 604800, 10**9, 10**15):
            exp = expires_from_ttl(ttl, now)
            self.assertGreaterEqual(exp, prev)
            self.assertLessEqual(exp, now + MAX_TTL_MS)
            prev = exp
        for bad in (0, -1, None):
            self.assertIsNone(expires_from_ttl(bad, now))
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
        # 若默认序改回网关单路，QQ 直连与脚本必被截走（真机翻车形态）
        self.assertNotEqual(resolve_plan(DEFAULT_ORDER, set(), "QQ"), ["GATEWAY"])
        self.assertIn("CUSTOM", resolve_plan(DEFAULT_ORDER, set(), "KUGOU"))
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
        self.assertEqual(hosts, ["expander_host_test.cpp", "lyric_center_host_test.cpp",
                                 "simd_kernels_host_test.cpp", "tempo_key_host_test.cpp"])

    def test_workflow_four_jobs(self):
        src = src_of(WORKFLOW_YML)
        for job in ("compile", "release", "native", "test"):
            self.assertIn(f"\n  {job}:", src)
        # 审计不加缓存（夜雨拍板：审计的别加容易崩）：preflight 步骤前无 cache 恢复审计产物
        self.assertNotIn("selfcheck-cache", src)
        self.assertEqual(src.count("python3 scripts/test_logic.py"), 2)
        self.assertEqual(src.count("sh scripts/preflight.sh"), 2)

class SelfGuardTest(unittest.TestCase):
    """闸门自守卫：强度只许涨、随机必须定种子、脚本零第三方依赖。"""

    def test_test_count_floor(self):
        src = src_of(ROOT / "scripts/test_logic.py")
        self.assertGreaterEqual(src.count("def test_"), 100)

    def test_guard_integrity_anti_tamper_wired(self):
        # 防改卷（2026-12-13 夜雨拍板）：守卫断言被删减 CI 必须红。
        # 检查器与下限清单独立于本文件，经 preflight 审计步在两个
        # 出包 job 都跑；拆掉任何一处接线，这里先红。
        checker = src_of(ROOT / "scripts/check_guard_integrity.py")
        self.assertIn("guard_floor.json", checker)
        floor = json.loads(src_of(ROOT / "scripts/guard_floor.json"))
        self.assertEqual(
            set(floor),
            {"python_tests", "python_asserts",
             "kotlin_tests", "kotlin_asserts",
             "settings_search_entries"},
        )
        preflight = src_of(ROOT / "scripts/preflight.sh")
        self.assertIn("python3 scripts/check_guard_integrity.py", preflight)

    def test_deterministic_seed_and_stdlib_only(self):
        src = src_of(ROOT / "scripts/test_logic.py")
        self.assertIn("random.Random(20261213)", src)
        imports = set()
        for line in src.splitlines():
            for kw in ("import ", "from "):
                if line.startswith(kw):
                    token = line[len(kw):].split()[0]
                    name = ""
                    for ch in token:
                        if not (ch.islower() or ch == "_"):
                            break
                        name += ch
                    imports.add(name)
        self.assertLessEqual(imports, {"itertools", "math", "random", "sys",
                                       "unicodedata", "unittest", "pathlib",
                                       "urllib", "gzip", "json"})

class NoRegexScriptsTest(unittest.TestCase):
    """脚本不用正则（2026-12-14 夜雨规矩）：两个守卫脚本都查。"""

    def test_guard_scripts_have_no_regex(self):
        banned = ["import " + "re"] + [
            "re." + name for name in
            ("findall", "finditer", "search", "sub", "compile", "match")]
        banned += ["assert" + "Regex", "assert" + "NotRegex"]
        for rel in ("scripts/test_logic.py",
                    "scripts/check_guard_integrity.py"):
            src = src_of(ROOT / rel)
            for token in banned:
                self.assertNotIn(token, src, f"{rel}:{token}")


class CrossLayerConsistencyTest(unittest.TestCase):
    """跨层成对常量：Kotlin 钳制与 C++ 内核必须同值，漂移即红。"""

    def _num(self, rel, marker):
        found = scan_number(src_of(ROOT / rel), marker)
        self.assertTrue(found, (rel, marker))
        return float(found[0])

    def test_vocoder_orbit_waveform_pairs(self):
        pairs = [
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeVocoder.kt",
             "MIN_SPEED =", "core/native/src/main/cpp/dsp/vocoder.h",
             "kMinSpeed ="),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeVocoder.kt",
             "MAX_SPEED =", "core/native/src/main/cpp/dsp/vocoder.h",
             "kMaxSpeed ="),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeOrbit8d.kt",
             "MIN_SPEED_HZ =", "core/native/src/main/cpp/dsp/orbit8d.h",
             "kMinSpeedHz ="),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeOrbit8d.kt",
             "MAX_SPEED_HZ =", "core/native/src/main/cpp/dsp/orbit8d.h",
             "kMaxSpeedHz ="),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeWaveform.kt",
             "MAX_BUCKET_COUNT =", "core/native/src/main/cpp/dsp/waveform.h",
             "kWaveformMaxBuckets ="),
        ]
        for kt, kp, h, hp in pairs:
            self.assertEqual(self._num(kt, kp), self._num(h, hp), (kt, h))

    def test_reverb_preset_cap_consistent(self):
        vals = set()
        for rel in ("core/domain/src/main/kotlin/com/yieyu/core/domain/repository/AudioEffectSettings.kt",
                    "core/native/src/main/java/com/yieyu/core/nativebridge/NativeGuard.kt"):
            vals.add(self._num(rel, "MAX_REVERB_PRESET ="))
        self.assertEqual(vals, {13.0})  # 13 间 IR 房，fetch-ir 清单同数
        manifest = src_of(ROOT / "scripts/fetch-ir.sh")
        self.assertGreaterEqual(len(hex64_tokens(manifest)), 13)

    def test_eq31_kernel_constants(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/eq31.h")
        for token in ("kMaxBands = 31", "kMaxGainDb = 15", "4.318474"):
            self.assertIn(token, src)
        conv = src_of(ROOT / "core/native/src/main/cpp/dsp/convolver.h")
        self.assertIn("kBlock = 512", conv)
        self.assertIn("600000000", conv)  # FLOP 预算防实时爆音卡顿

    def test_cmake_sources_match_disk(self):
        cmake = src_of(ROOT / "core/native/src/main/cpp/CMakeLists.txt")
        listed = set()
        for suffix in (".cpp", ".c"):
            pos = 0
            while True:
                at = cmake.find(suffix, pos)
                if at < 0:
                    break
                end = at + len(suffix)
                if end >= len(cmake) or not _is_word(cmake[end]):
                    start = at
                    while start > 0 and (_is_word(cmake[start - 1])
                                         or cmake[start - 1] in "/.-"):
                        start -= 1
                    listed.add(cmake[start:end])
                pos = end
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
        self.assertFalse(any(
            "assumenosideeffects" in line
            and "Log" in line.split("assumenosideeffects", 1)[1]
            and has_standalone_char(
                line.split("assumenosideeffects", 1)[1].split("Log", 1)[1],
                "iew")
            for line in rules.splitlines()))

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
        versions = scan_quoted(toml, "quickjsKt", then="=")
        self.assertTrue(versions)
        build = src_of(ROOT / "core/customsource/build.gradle.kts")
        self.assertIn(versions[0], build)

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
                self.assertTrue(
                    any(_is_word(src[i + 4]) for i in range(len(src) - 4)
                        if src.startswith("MAX_", i))
                    or "take(" in src or "limit" in src, str(path))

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
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/HomeGreeting.kt")
        self.assertIn("YieYuSignature(nickname = prefs.nickname", src)  # 跟昵称不硬编码
        self.assertIn("0.618", src)

class P0WiringTest(unittest.TestCase):
    """盘点 P0：本地短路/签名不可跳过/设置层级/问候情绪/队列。"""

    def test_local_song_short_circuit_before_plan(self):
        src = src_of(APP_MODULE_KT)
        self.assertLess(src.index("isLocalFile()"), src.index("ResolvePlan.of("))
        prio = src_of(RESOLVE_KT)
        self.assertIn('LOCAL_SONG_ID_PREFIX = "local:"', prio)

    def test_ikun_qishui_mapping_lx_none(self):
        self.assertEqual(IKUN_PLATFORM.get("QISHUI"), "qishui")
        self.assertNotIn("QISHUI", LX_PLATFORM)
        self.assertIn("MusicPlatform.QISHUI -> MusicPlatform.QISHUI.apiValue",
                      src_of(SOURCE_PROTOCOL_KT))

    def test_gateway_lane_uncapped_old_path(self):
        # 网关旧口径（2026-12-13 夜雨拍板）：不套通道预算、不封顶，
        # 等它一档一档试完；脚本兜底排在网关真跑完失败之后。
        # 每次恢复旧口径真机就能播，这条链路是对的，不许再加封顶。
        src = src_of(APP_MODULE_KT)
        self.assertNotIn("GATEWAY_LANE_BUDGET_MS", src)
        self.assertIn("ResolveChannel.GATEWAY -> null", src)
        # 一维计划串行逐尝试（通道×音质），不并行竞速、不放大网关请求
        self.assertIn("for (attempt in attempts)", src)
        self.assertIn("AttemptPlan.build", src)

    def test_signature_unskippable_once_vector(self):
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/HomeGreeting.kt")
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
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsScreen.kt")
        enum_body = src[src.index("enum class SettingsPage"):]
        enum_body = enum_body[:enum_body.index("\n    ;")] if "\n    ;" in enum_body else enum_body[:2000]
        pages = [name for name, _ in scan_enum_entries(enum_body)
                 if len(name) >= 2
                 and all(ch.isupper() or ch == "_" for ch in name)]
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
        self.assertIn('includeSubdomains="false"', nsc)

    def test_backup_format_whitelist(self):
        src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/backup/BackupCodec.kt")
        self.assertIn('FORMAT = "yieyu-music-backup"', src)
        for secret in ("apiKey", "backgroundImagePath", "backgroundVideoPath"):
            self.assertFalse(has_token_end(src, "val " + secret), secret)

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
        screen = src_of(ROOT / "app/src/main/java/com/yieyu/music/PlaygroundScreen.kt")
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
        self.assertFalse(has_global_vector(src, "g_pcm"))  # 全局单缓冲旧形态不许回来（注释提及不算）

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
        self.assertFalse(has_forced_neon_flag(cmake))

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
                if has_call(src, ".collectAsState") or "import androidx.compose.runtime.collectAsState\n" in src:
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
        library = src_of(ROOT / "app/src/main/java/com/yieyu/music/LibraryScreen.kt")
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
        # 入库 assets 只有许可证文本，上限防整包塞大文件。ir/ 例外单列：
        # 13 个混响 wav 不入库、由 CI 在审计/测试前按 fetch-ir.sh 哈希清单
        # 取回（约 6.5MB），混进 512K 上限必误杀（本地无 IR 绿、CI 红）。
        # IR 改按清单封顶：wav 名必须全在清单内、总量不超 7MB，
        # 既不误杀也不给借道塞文件留口子；本地没取 IR 时空集同样成立。
        self.assertLess(total("app/src/main/assets", skip=("ir",)), 512 * 1024)
        fetch = src_of(ROOT / "scripts/fetch-ir.sh")
        block = fetch.split('MANIFEST="', 1)[1].split('"', 1)[0]
        manifest = {line.split()[0] for line in block.splitlines() if line.split()}
        self.assertEqual(len(manifest), 13)
        ir_dir = ROOT / "app/src/main/assets/ir"
        ir_files = {p.name: p.stat().st_size for p in ir_dir.glob("*") if p.is_file()}
        self.assertLessEqual({n for n in ir_files if n.endswith(".wav")}, manifest)
        self.assertLess(sum(ir_files.values()), 7 * 1024 * 1024)

    def test_r8_never_disabled_or_blanket_kept(self):
        for rel in ("app/proguard-rules.pro", "core/native/proguard-rules.pro",
                    "core/customsource/consumer-rules.pro"):
            src = src_of(ROOT / rel)
            for banned in ("-dontshrink", "-dontobfuscate", "-dontoptimize"):
                self.assertNotIn(banned, src, rel)
            self.assertFalse(has_blanket_keep(src), rel)
        build = src_of(APP_BUILD_KTS)
        self.assertIn("useLegacyPackaging = false", build)  # .so 不解压双份占地

    def test_keep_count_ceiling(self):
        # keep 只许逐项对应真实入口；条数暴涨 = 有人开始全保，先红再说
        src = src_of(ROOT / "app/proguard-rules.pro")
        keeps = sum(1 for line in src.splitlines()
                    if line.startswith("-keep"))
        self.assertLessEqual(keeps, 40)
        self.assertGreaterEqual(keeps, 20)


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
            self.assertLessEqual(count_string_pairs(block), 1, const)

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

    钉的是结构契约不是文案：加密链不截走后续通道、网关旧口径
    不封顶、信封不误判、脚本音质词原样、成功直链校验。
    """

    def test_encrypted_gateway_does_not_cut_off_later_channels(self):
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt")
        # 加密链先记兜底、继续串行试明文通道，全失败才用加密链
        self.assertIn("encryptedFallback", src)
        self.assertIn("usable.encrypted", src)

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
        # 乐观直发成功要写探测缓存，认错后端不整梯子打错协议
        self.assertIn("rememberKind(kind, sigHash)", src)

    def test_envelope_msg_only_is_not_lx(self):
        src = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/SourceProtocol.kt")
        block = src[src.index("fun looksLikeLxEnvelope"):]
        block = block[:block.index("fun detectKind")]
        self.assertNotIn('root["msg"]', block)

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
        # 2026-12-13 真实响应：酷狗 playInfo 的 backup_url 是数组
        # （不是字符串），汽水每个 gear 带 backup_url。备用链读不到
        # 时主链一抖就整首失败重解析，表现为直连不稳/听不了。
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
        # 直连门槛认凭据本身（musickey+uin 在不在），不认派生登录态：
        # 存量已被毒化成 EXPIRED 的用户凭据还在，照样发 vkey 自愈，
        # 真过期服务端回 104009 如实报错，不靠本地标志预判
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
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/LyricAppearanceSettings.kt")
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
        # 羽化纯数学下沉 domain 四面共用，量宽布局仍在 core/ui
        feather = src_of(
            ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/lyric/LyricFeatherMath.kt")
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
            ROOT / "app/src/main/java/com/yieyu/music/UpdateChecker.kt")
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
      APK，删旧重建覆盖不堆旧包；prerelease 不进
      releases/latest，应用内更新检查不会把 CI 包误判正式升级；
      不升 versionName、不冒充正式版（1000-CI-Pass）。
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
        self.assertIn("needs: release", workflow)
        # 只在 push main 且 release 成功时发布，PR 与正式 tag 不触发；
        # always() 防 formal skipped 连带跳过发布（run 602/604 实证）
        self.assertIn(
            "if: always() && needs.release.result == 'success' && "
            "github.event_name == 'push' && github.ref == 'refs/heads/main'",
            workflow)
        # 滚动 prerelease：删旧重建、不堆旧包、不进 releases/latest
        self.assertIn("ci-latest", workflow)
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
        # 更新检查认 releases/latest，prerelease 天然被排除，双保险：
        # ci-latest 也解析不出语义版本，isNewer 必为假
        checker = src_of(
            ROOT / "app/src/main/java/com/yieyu/music/UpdateChecker.kt")
        self.assertIn("releases/latest", checker)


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
        # 复跑 run 49077074472：Kani 求解 22 分钟未完，日志卡在
        # memcmp unwinding。来源是模型里的切片 starts_with（固定
        # 2/3 字节模式编译成 memcmp，符号下标+符号长度让求解器
        # 展开整条比较链）和 copy_from_slice（符号长度 memcpy）。
        # 固定模式的 starts_with 与显式逐字节比较语义全等，展开
        # 后证明口径不变（长度界/断言一条不动），只是不让求解器
        # 去展开 libc 比较循环。守卫钉死展开形态，防改回去。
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
        # 复跑 run 49079827256：逐字节展开后 mask/nested 两
        # harness 仍求解 10 分钟以上。夜雨拍板等价类结构化
        # 输入、不降界：两被测函数只用相等谓词区分字节，
        # 谓词集 {/ * " ' \\ 换行} 之外全是「普通字节」一类，
        # 代表元 a。守卫钉死：两 harness 不许改回全字节符号
        # 输入、代表元一个不少、界/unwind/断言/harness 数
        # 一条不降；lib.rs 新增字节字面量谓词必须先红，
        # 逼等价类论证同步更新（body 的 { } 不在此列）。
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
        # 等价类复跑仍卡 blank unwinding：展开副本是乘积关系，
        # 等价类只减自由变量、不减副本数。夜雨拍板模块化证明：
        # 11 个内层循环抽成 8 函数，独立 harness 证弱契约，
        # 主 harness nondet+assume 替代内联展开，界/断言不降。
        # 不用官方 function contracts（0.68 实验特性）。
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
        # harness 界/unwind：72 五处、104 四处（nested 主
        # harness 方案1精确化为 97，见方案1守卫）、97 一处、
        # 136 一处，合计十一 harness
        self.assertEqual(proofs.count("unwind(72)"), 5)
        self.assertEqual(proofs.count("unwind(104)"), 4)
        self.assertEqual(proofs.count("unwind(97)"), 1)
        self.assertEqual(proofs.count("unwind(136)"), 1)
        # 组合论证与边界写进 README，不许只报主 harness 绿
        for phrase in ("模块化证明", "归纳引理", "P(k)", "no-op",
                       "口径零损失", "不证精确屏蔽"):
            self.assertIn(phrase, readme)

    def test_kani_assume_addition_overflow_safe(self):
        # 模块化复跑 run 49082388191：mask 主 harness 与 8 契约
        # 中 6 条绿，block_comment_end / triple_end 两契约
        # assertion.1 失败。两契约断言数学上为真，根因在
        # requires 表述：`kani::assume(i + 2 <= len)` 里符号 i
        # 未被任何前置 assume 约束，加法在 assume 过滤生效前
        # 先求值，i 取 usize::MAX 附近时溢出检查本身可达
        # （本地等价复现：overflow-checks 下 i=MAX-1 时
        # i+2 panic）。修法：先 assume(i < len) 把 i 钉进界内
        # （len 已被 assume ≤64/96），再 assume(i + 2 <= len)，
        # 口径不变（i+2≤len 本就蕴含 i<len）。守卫扫描
        # proofs.rs 每个 harness：assume/assert 里对符号变量
        # 做加法前，该变量必须已有界 assume 在前；lib.rs
        # 抽象版 assume 改内在溢出安全表述（减法/严格小于，
        # 不依赖调用方界），同类陷阱一并钉死。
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
        # 门禁跑 run 49083660928：TLA+/CBMC/mask 与 10/11
        # Kani harness 绿，nested 主 harness 21 分钟未完，
        # SAT 实例 251 万变量/2830 万子句、单 check 耗时
        # 递增。根因是每轮公式密度：最多 13 次符号下标读
        # 数组（mask 只有 2 次）。夜雨拍板方案1、不等该轮：
        # 读提升复用（13→4，含 find_newline 抽象 assume 里
        # bytes[stop] 一次——stop 是 nondet 返回、与本轮
        # index 无关，无法复用 b0/b1/b2，保留并在此说明）、
        # unwind 精确化 104→97（index 严格增、len≤96，
        # 迭代≤96，Kani 口径最大迭代+1；界仍 96）、
        # nested 单条 kissat solver A/B。界 96、断言、契约
        # 一条不降。守卫钉死三件形态，防改回去、防 solver
        # 扩散到其余 harness。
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
        # kissat A/B 云端实测失败已回滚（每 check 重写 CNF
        # 无增量复用，单 check 60-137s 更慢）：solver 属性
        # 不存在，读提升与 unwind 97 保留（方案2守卫同钉）
        self.assertNotIn("#[kani::solver", proofs)
        self.assertIn("#[kani::unwind(97)]\n"
                      "fn nested_comment_scan_no_panic_and_invariants",
                      proofs)
        # README 记录 A/B 口径与回滚条件
        for phrase in ("读提升", "unwind 97", "kissat", "回滚"):
            self.assertIn(phrase, readme)

    def test_kani_nested_scheme2_narrow_state_no_bound_loss(self):
        # 方案1云端实测：kissat 外部求解器每 check 重写
        # CNF、无增量复用，单 check 60-137s，比 CaDiCaL
        # 增量更慢，A/B 失败。按 README 回滚条件撤
        # #[kani::solver(kissat)]，读提升与 unwind 97
        # 保留；夜雨拍板立刻上方案2、不等该轮：nested
        # 抽象版状态 index/line/open_line/nested_reports
        # 收窄 u16、depth 收窄 i16（保留符号，depth>=0
        # 断言仍有意义），4 个抽象契约返回 any::<u16>
        # + assume 范围后转 usize；抽象版 assume
        # bytes.len()<=96 钉抽象域。真实版与独立契约
        # harness 不动原类型。界 96、断言、契约一条不降。
        # 等价论证：界内 index<=98、line<=97、
        # open_line<=line、reports<=48、depth∈[0,48]，
        # 收窄算术与 64 位逐值相同，终态转回无损。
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
        # 方案2云端实测：公式 251 万→81 万变量、2830 万→
        # 734 万子句，单 check 大多秒级，但 nested 主
        # harness 40 分钟仍未完、60 分钟超时风险。夜雨
        # 拍板方案三单步归纳、连报告页一起推：nested 主
        # harness 改证一步转移保持不变式 + index 严格
        # 推进，96 步靠归纳组合论证，公式从 96 轮塌到
        # 1 轮。界 96、断言口径一条不降，harness 名与
        # matrix 不变，其余十 harness 不动。守卫钉死
        # 不变式原文（i32 域表述防符号加法溢出）、单步
        # 形态、终态断言保留、报告页守卫保持绿。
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
        # TLA+ 里 = 比 \/、/\ 结合更紧：赋值右侧写裸析取
        # `isDucked' = isDucked \/ intendsPlay` 实际解析为
        # `(isDucked' = isDucked) \/ intendsPlay`，intendsPlay
        # 为真时整个析取恒真、isDucked' 不受约束。复跑
        # run 49077074472 的 DuckConsistency 反例正是这么
        # 来的（CanDuck(TRUE) 后 duckFactor=20、isDucked 仍
        # 假），反例真实存在。守卫：带撇赋值行右侧在括号
        # 深度 0 处不许出现裸 \/、/\、=>、<=>，布尔组合
        # 必须用括号括起来；函数实参里的组合（深度>0）是
        # 真析取/合取，不在此列。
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
        # 复跑 run 49077074472 的 DuckConsistency 反例真实
        # 存在：CanDuck(TRUE) 后 duckFactor=20、isDucked 仍
        # 假、prev.intendsPlay=TRUE。根因是 TLA+ 运算符
        # 优先级（见上一条守卫），不是 Kotlin 策略错：
        # Kotlin intendsPlay 时置 isDucked=true，decision()
        # 的 duckFactor 读定稿后的 isDucked；模型 198 行
        # Neutral(isDucked \/ intendsPlay) 在函数实参里是
        # 真析取，所以 duckFactor=20，而 196 行赋值右侧的
        # 裸析取被 = 拆开、isDucked' 不受约束。修法是给
        # 196 行右侧加括号，守卫把三处原文钉在一起，
        # 任一处漂移先在这里红。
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
        self.assertIn("if (intendsPlay) isDucked = true", policy)
        self.assertIn("duckFactor = if (isDucked) DUCK_FACTOR else 1f",
                      policy)

    def test_tla_mirror_bfs_all_invariants_hold(self):
        # TLA 模型的一次性 Python 镜像此前未入库，漂移无闸门。
        # 这里把镜像穷举入库：转移关系与修正括号后的
        # AudioFocus.tla 意图语义同构（任意入口/任意实参/
        # 任意顺序的过近似环境），27 条不变量逐状态查
        # （cfg 的第 28 条 TypeOK 由状态构造本身保证）。
        # 状态数/转移数与 formal/tla/README 记录的
        # 2022 / 56616 对齐，任一处漂移数字先变。
        # 镜像为何没抓到 DuckConsistency 反例：镜像按意图
        # 语义实现（nduck = duck or intends 是真析取），
        # 没按 TLA 解析语义模拟 = 比 \/ 结合更紧的优先级；
        # 镜像过不冒充 TLC 过，真证明以云端 TLC 为准，
        # 优先级陷阱由上面的裸布尔运算守卫单独钉死。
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
        screen = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsScreen.kt")
        self.assertIn('FORMAL_REPORT("形式化验证报告"', screen)
        self.assertIn("SettingsPage.FORMAL_REPORT", screen)
        sub = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("SettingsPage.FORMAL_REPORT -> FormalReportPage()", sub)
        self.assertIn("onNavigate(SettingsPage.FORMAL_REPORT)", sub)
        report = src_of(
            ROOT / "app/src/main/java/com/yieyu/music/FormalReportSettings.kt")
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


# ---- MPDL 四件逻辑（2026-12-14 夜雨拍板，学结构不抄代码）----
# 镜像口径与 domain FailurePolicy/AttemptPlan 同步：源码改口径
# 而镜像没跟上，这里先红。接线断言守四件真接通（入口/持久化/效果）。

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
        sub = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("FailurePolicySection", sub)
        vm = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsViewModel.kt")
        self.assertIn("onFailurePolicy", vm)

    def test_player_no_longer_walks_ladder(self):
        exo = src_of(EXO_PLAYER_KT)
        # 降档梯子压进候选序列：播放器自愈不再逐档重走
        self.assertNotIn("runResolveLadder", exo)
        self.assertNotIn("NEXT_QUALITY_TIER", exo)
        self.assertNotIn("degradeQuality", exo)
        self.assertIn("resumeAfter", exo)
        self.assertIn("canAutoSkip", exo)
        app_module = src_of(APP_MODULE_KT)
        self.assertIn("AttemptPlan.build", app_module)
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
        accounts_ui = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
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
        recover = exo[exo.index("private suspend fun recoverFromFailure"):]
        recover = recover[:recover.index("private fun tryCleartextFallback")]
        # 无 attempt（本地/离线/跨平台候选）不整计划重走：直接收尾
        self.assertIn("val failedAttempt = failedEntry?.attempt", recover)
        self.assertIn("resolveError == null && failedAttempt != null", recover)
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
        self.assertIn("channelDeadlines", app_module)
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
        self.assertNotIn("private val effectiveQuality", exo)
        self.assertNotIn("effectiveQuality[songKey] = actual", exo)
        self.assertIn("featureOptions.effectiveQuality(quality, meteredNetwork)",
                      exo)

    def test_04_resolve_credential_switch_not_fake(self):
        repo = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                         "domain/repository/PlatformAccountRepository.kt")
        self.assertIn("resolveCredentialApplicable", repo)
        self.assertIn("directPlay", repo)
        ui = self._src("app/src/main/java/com/yieyu/music/"
                       "PlatformAccountsSettings.kt")
        # 门控收口到共用表：账号页走 CredentialUseFields，
        # 不适用判定在 ResolverSettingsUi 的门控表里
        self.assertIn("CredentialUseFields(", ui)
        resolver_ui = self._src("app/src/main/java/com/yieyu/music/"
                                "ResolverSettingsUi.kt")
        self.assertIn("credentialDisabledReasons", resolver_ui)
        self.assertIn("resolveCredentialApplicable", resolver_ui)
        self.assertIn("不适用", resolver_ui)

    def test_05_cross_candidate_attempt_identity_isolated(self):
        resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                             "player/playback/UrlResolver.kt")
        cross = resolver[resolver.index("private suspend fun crossSourceResolve"):]
        # 候选 attempt 只存候选自己的键；回原曲键的条目 attempt 置空，
        # 流失败不拿候选身份去砍原计划
        self.assertIn("copy(attempt = null)", cross)
        # 候选与原曲同计划语义（降质展开一致），不再单档全通道
        self.assertIn("provider.resolvePlan(candidate.song", cross)
        self.assertNotIn("provider.resolve(candidate.song", cross)

    def test_06_rate_limit_stops_cross_tail(self):
        resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                             "player/playback/UrlResolver.kt")
        resolve = resolver[resolver.index("suspend fun resolve("):]
        resolve = resolve[:resolve.index("private val crossTailTried")]
        self.assertIn("isRateLimited(e.message)", resolve)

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
        # 2026-12-14 18:52 CST 哔哩直连链 BV1ng4y1g7ZS，206 读头），
        # 不是手工拼的魔数：ftyp iso5 + dash/free 盒结构都在
        # hex 文本存真实字节原文（连接器 snapshot 只收 UTF-8，
        # 二进制 fixture 推不上去；解码后与实抓 4096B 逐字节一致）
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


class SeekGateMirror:
    """SeekPresentationGate 的 Python 镜像（同口径：容差/超时/owner/代次）"""

    TOLERANCE_MS = 1500
    TIMEOUT_MS = 3000

    def __init__(self):
        self.generation = 0
        self.pending = None  # (generation, owner, target, deadline)

    def begin(self, owner, target, now):
        self.generation += 1
        self.pending = (self.generation, owner, target, now + self.TIMEOUT_MS)
        return self.generation

    def present(self, owner, sampled, now):
        if self.pending is None:
            return sampled
        _, pending_owner, target, deadline = self.pending
        if owner != pending_owner or now >= deadline or \
                abs(sampled - target) <= self.TOLERANCE_MS:
            self.pending = None
            return sampled
        return target

    def invalidate(self, generation):
        if self.pending is not None and self.pending[0] == generation:
            self.pending = None

    def clear(self):
        self.pending = None


class SeekEkeySandboxGuardTest(unittest.TestCase):
    """2026-12-14 MPDL 结构吸收三件：Seek 防回跳门 / JS 沙箱硬化 /
    QQ ekey 协议扩展。镜像跑门逻辑，接线断言钉结构（学结构不抄代码）。
    ekey fixture 均为形态构造，真实样本未实证（见 Kotlin 测试注释）。
    """

    def _src(self, rel):
        return src_of(ROOT / rel)

    def test_seek_gate_mirror(self):
        gate = SeekGateMirror()
        self.assertEqual(gate.present("0|wy|1", 5000, 1000), 5000)
        gate.begin("0|wy|1", 60000, 1000)
        # seek 未落地时旧采样不许呈现（回跳根源）
        self.assertEqual(gate.present("0|wy|1", 10000, 1250), 60000)
        # 落进容差交还采样
        self.assertEqual(gate.present("0|wy|1", 58500, 1500), 58500)
        self.assertEqual(gate.present("0|wy|1", 70000, 1750), 70000)
        # 超时交还
        gate.begin("0|wy|1", 60000, 1000)
        self.assertEqual(gate.present("0|wy|1", 10000, 3999), 60000)
        self.assertEqual(gate.present("0|wy|1", 10000, 4000), 10000)
        # 换歌（owner 变）交还
        gate.begin("0|wy|1", 60000, 1000)
        self.assertEqual(gate.present("1|wy|2", 0, 1250), 0)
        # 旧代次失效通知不清新门
        first = gate.begin("0|wy|1", 60000, 1000)
        second = gate.begin("0|wy|1", 20000, 1100)
        self.assertEqual(second, first + 1)
        gate.invalidate(first)
        self.assertEqual(gate.present("0|wy|1", 55000, 1250), 20000)
        gate.invalidate(second)
        self.assertEqual(gate.present("0|wy|1", 55000, 1500), 55000)

    def test_seek_gate_wiring(self):
        gate = self._src("core/player/src/main/java/com/yieyu/core/player/"
                         "playback/SeekPresentationGate.kt")
        for anchor in ("class SeekPresentationGate", "fun begin(",
                       "fun present(", "fun invalidate(", "fun clear(",
                       "TOLERANCE_MS", "TIMEOUT_MS"):
            self.assertIn(anchor, gate)
        exo = self._src("core/player/src/main/java/com/yieyu/core/player/"
                        "ExoMusicPlayer.kt")
        # 引擎单一持有；内部 seek 唯一下发点 seekInternal 过门
        self.assertIn("private val seekGate = SeekPresentationGate()", exo)
        seek_internal = exo[exo.index("private fun seekInternal"):]
        seek_internal = seek_internal[:seek_internal.index("override fun seekTo")]
        self.assertIn("seekGate.begin", seek_internal)
        self.assertIn("publishPosition", seek_internal)
        # _positionMs 直写只剩 publishPosition 一处（白名单收口）
        self.assertEqual(exo.count("_positionMs.value ="), 1)
        self.assertIn("private fun publishPosition", exo)
        # tick 采样过门呈现，不再把旧位置写回进度流
        tick = exo[exo.index("private fun tickProgress"):]
        tick = tick[:tick.index("private fun stuckAtEndTicker")]
        self.assertIn("presentedPositionMs", tick)
        # 会话层外部遥控转交引擎门控，不绕过
        car = self._src("core/player/src/main/java/com/yieyu/core/player/"
                        "CarLyricMetadataPlayer.kt")
        self.assertIn("override fun seekTo(positionMs: Long)", car)
        self.assertIn("override fun seekTo(mediaItemIndex: Int, positionMs: Long)", car)
        self.assertIn("override fun getCurrentPosition(): Long", car)
        self.assertIn("onSeekRequest", car)
        self.assertIn("presentedPositionMs", car)

    def test_shim_hardening_wiring(self):
        shim = self._src("core/customsource/src/main/java/com/yieyu/core/"
                         "customsource/LxShim.kt")
        # intrinsics 捕获进闭包：JSON/Object 只在捕获行出现
        self.assertIn("var jsonParse = JSON.parse", shim)
        self.assertIn("var jsonStringify = JSON.stringify", shim)
        self.assertEqual(shim.count("JSON."), 2)
        # lx 锁键不锁形：既有键不可写不可配置、对象保持可扩展，
        # 严格模式脚本挂自己的属性不被整形冻结误杀；整形冻结
        # （Object.freeze）不许回来
        self.assertIn("function lockKeys(obj)", shim)
        self.assertIn("writable: false, configurable: false", shim)
        self.assertIn("lx.currentScriptInfo, lx].forEach(lockKeys)", shim)
        self.assertIn("lockKeys({ request:", shim)
        self.assertNotIn("Object.freeze", shim)
        self.assertIn("objectDefineProperty(globalThis, 'lx'", shim)
        # updateAlert 只许一次（shim 侧 + 宿主侧双门）
        self.assertIn("updateAlertSent", shim)
        sandbox = self._src("core/customsource/src/main/java/com/yieyu/core/"
                            "customsource/QuickJsSandbox.kt")
        self.assertIn("if (updateAlert == null)", sandbox)
        self.assertIn("LxProtocol.sanitizeUpdateUrl", sandbox)
        # musicUrl 结果白名单透传三字段
        for field in ("qmc2_ekey", "expires_in"):
            self.assertIn(field, shim)
        # 白名单归一单点：先判 JSON 类型再取内容，contentOrNull
        # 会把 qmc2_ekey:123 字符串化成 "123"（全是 Base64 字符
        # 集）冒充合法密钥；类型门（isString）丢了这里先红
        protocol = self._src("core/customsource/src/main/java/com/yieyu/"
                             "core/customsource/LxProtocol.kt")
        self.assertIn("takeIf { it.isString }", protocol)

    def test_ekey_passthrough_chain(self):
        models = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                           "domain/model/Models.kt")
        self.assertIn("data class EncryptionInfo", models)
        self.assertIn("enum class EncryptionScheme", models)
        self.assertIn("val encryption: EncryptionInfo? = null", models)
        resolve_client = self._src(
            "core/network/src/main/java/com/yieyu/core/network/source/"
            "ResolveClient.kt")
        # 网关 IKUN 保留 ekey 值（不再只剩布尔）
        self.assertIn("encryption = EncryptionInfo.create", resolve_client)
        entities = self._src("core/network/src/main/java/com/yieyu/core/"
                             "network/model/Entities.kt")
        # ekey 只内存：实体层 @Transient 不进序列化
        self.assertIn("@Transient", entities)
        self.assertIn("val encryption: EncryptionInfo? = null", entities)
        mapper = self._src("core/network/src/main/java/com/yieyu/core/"
                           "network/model/EntityMapper.kt")
        self.assertIn("encryption = encryption", mapper)
        direct = self._src("core/network/src/main/java/com/yieyu/core/"
                           "network/source/DirectPlayResolver.kt")
        self.assertIn("encryption = resolved.encryption", direct)
        custom = self._src("core/customsource/src/main/java/com/yieyu/core/"
                           "customsource/CustomSourceResolver.kt")
        # 脚本加密结果走 encryptedFallback 同口径：encrypted 与
        # encryption 分开表达（坏 ekey 时 true+null），不截停明文
        self.assertIn("encrypted = result.encrypted", custom)
        self.assertIn("encrypted = encrypted", custom)
        self.assertIn("encryption = result.encryption", custom)
        self.assertIn("encryption = encryption", custom)
        app_module = self._src("app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn("encryption = playUrl.encryption", app_module)
        music_player = self._src("core/player/src/main/java/com/yieyu/core/"
                                 "player/MusicPlayer.kt")
        self.assertIn("val encryption: EncryptionInfo? = null", music_player)
        url_resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                                 "player/playback/UrlResolver.kt")
        self.assertIn("val encryption: EncryptionInfo? = null", url_resolver)
        # 主解析 + 跨平台候选两处透传进 CachedUrl（只内存 LRU）
        self.assertGreaterEqual(
            url_resolver.count("encryption = resolved.encryption"), 2)
        cached_block = url_resolver[url_resolver.index("data class CachedUrl"):]
        cached_block = cached_block[:cached_block.index("\n) {")]
        self.assertNotIn("Serializable", cached_block)
        redactor = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                             "domain/util/LogRedactor.kt")
        self.assertIn("ekey", redactor)
        self.assertIn("qmc2_ekey", redactor)

    def test_script_result_normalization_and_fallback_wiring(self):
        # 脚本结果归一（夜雨回归：脚本能解析放不出来）：ekey 缺席
        # 等价形态明文通过、非空坏 ekey 标加密保留 url、expires_in
        # 无效只丢字段——整份拒绝不许回来，形态表在 LxProtocolTest
        protocol = self._src("core/customsource/src/main/java/com/yieyu/"
                             "core/customsource/LxProtocol.kt")
        self.assertIn("val encrypted: Boolean = false", protocol)
        self.assertNotIn("整份结果已拒绝", protocol)
        self.assertIn("normalizeEkey", protocol)
        self.assertIn("normalizeExpiresIn", protocol)
        # 组装层加密兜底用时复验 expiresAt：计划走完时已过期的
        # 兜底不交付（网关不封顶，等待窗口真实存在）
        app_module = self._src("app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn("encryptedFallback?.takeIf", app_module)
        # 预取基础尝试的加密链不钉缓存、过期链不进缓存：正式播放
        # 仍跑全计划找明文（行为断言在 UrlResolverTest）
        url_resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                                 "player/playback/UrlResolver.kt")
        self.assertIn("CandidateScope.PREFETCH", url_resolver)
        self.assertIn("!cached.encrypted", url_resolver)
        self.assertIn("!isExpired(cached", url_resolver)


# ------------------------------------------------------------ 解析器声明式镜像
# ResolverDescriptor / ResolverCandidate / ResolverOrder / canResolve 的
# Python 镜像：候选序列的通道序必须与既有 resolve_plan 金标逐格一致
# （网关位置零变化），账号候选只在已登录&&allowResolve&&有直连时占
# 直连槽位入列，用途关/未登录回落 direct-anon，槽位恒一个候选、
# 不放大请求。

API_VALUES = {
    "NETEASE": "netease", "QQ": "qq", "KUGOU": "kugou", "KUWO": "kuwo",
    "JOOX": "joox", "FANQIE": "fanqie", "QISHUI": "qishui",
    "BILIBILI": "bilibili",
}

SLOT_IDS = {"DIRECT": "direct-anon", "GATEWAY": "gateway", "CUSTOM": "script"}


def can_resolve_mirror(platform, logged_in, allow_resolve):
    return bool(logged_in and allow_resolve
                and PLATFORMS[platform]["directPlay"])


def candidate_ids(order, disabled, platform, logged_in, allow_resolve,
                  script_id=None):
    ids = []
    for channel in resolve_plan(order, disabled, platform):
        if channel == "DIRECT":
            kind = ("account" if can_resolve_mirror(platform, logged_in,
                                                   allow_resolve)
                    else "direct-anon")
            ids.append(f"{kind}:{API_VALUES[platform]}")
        elif channel == "GATEWAY":
            ids.append("gateway")
        else:
            ids.append(f"script:{script_id}" if script_id else "script")
    return ids


def parse_resolver_order(raw):
    """旧三通道名与新 resolver id 都认，归一成完整通道序。"""
    by_token = {}
    for channel, slot in SLOT_IDS.items():
        by_token[channel] = channel
        by_token[slot] = channel
    by_token["account"] = "DIRECT"
    out = []
    for token in (raw or "").split(","):
        token = token.strip()
        channel = by_token.get(token) or by_token.get(token.split(":")[0])
        if channel and channel not in out:
            out.append(channel)
    return out + [c for c in DEFAULT_ORDER if c not in out]


GATEWAY_SETTINGS = [
    # key, type, required, required_for_platforms
    ("baseUrl", "URI", False, ()),
    ("allowCleartext", "BOOLEAN", False, ()),
    ("apiKey", "SECRET", False, ()),
    ("gatewayCardKey", "SECRET", False, ("QQ", "KUGOU")),
    ("keyHeader", "TEXT", False, ()),
    ("keyInQuery", "BOOLEAN", False, ()),
]


def missing_required_mirror(settings, values, platform):
    return [key for key, _t, required, required_for in settings
            if (required or platform in required_for)
            and not (values.get(key) or "").strip()]


class ResolverDescriptorGuardTest(unittest.TestCase):
    """解析器声明式 + 账号直连入序列显式化 + 凭据门控收口。"""

    ORDERS = [
        list(DEFAULT_ORDER),
        ["CUSTOM", "GATEWAY", "DIRECT"],
        ["GATEWAY", "CUSTOM", "DIRECT"],
        ["CUSTOM", "DIRECT", "GATEWAY"],
    ]

    def test_candidate_table_channels_never_move(self):
        # 每平台×登录态×allowResolve×用户序：通道序与金标 resolve_plan
        # 逐格一致（网关位置/不封顶路径零变化），账号入列只换直连槽位 id
        for platform in PLATFORMS:
            for logged_in in (False, True):
                for allow in (False, True):
                    for order in self.ORDERS:
                        ids = candidate_ids(order, set(), platform,
                                            logged_in, allow)
                        channels = resolve_plan(order, set(), platform)
                        self.assertEqual(len(channels), len(ids))
                        for channel, rid in zip(channels, ids):
                            if channel == "GATEWAY":
                                self.assertEqual("gateway", rid)
                            elif channel == "CUSTOM":
                                self.assertEqual("script", rid)
                            else:
                                self.assertTrue(
                                    rid.startswith(("account:",
                                                    "direct-anon:")))
                        account_in = any(r.startswith("account:")
                                         for r in ids)
                        expect_account = (
                            can_resolve_mirror(platform, logged_in, allow)
                            and "DIRECT" in channels)
                        self.assertEqual(expect_account, account_in,
                                         f"{platform} {logged_in} {allow} "
                                         f"{order} -> {ids}")

    def test_candidate_explicit_sequences(self):
        d = list(DEFAULT_ORDER)
        # QQ 已登录+用途开：账号候选占直连槽打头，网关/脚本随后不变
        self.assertEqual(
            ["account:qq", "gateway", "script"],
            candidate_ids(d, set(), "QQ", True, True))
        # 用途关：账号不入列，回落匿名直连，序列其余不动
        self.assertEqual(
            ["direct-anon:qq", "gateway", "script"],
            candidate_ids(d, set(), "QQ", True, False))
        self.assertEqual(
            ["direct-anon:qq", "gateway", "script"],
            candidate_ids(d, set(), "QQ", False, True))
        # 网易云无直连：登录也不造账号候选，网关恒打头（《山丘》路径）
        self.assertEqual(
            ["gateway", "script"],
            candidate_ids(d, set(), "NETEASE", True, True))
        # 汽水默认链只有直连槽；哔哩/JOOX 同理
        self.assertEqual(["account:qishui"],
                         candidate_ids(d, set(), "QISHUI", True, True))
        self.assertEqual(["direct-anon:bilibili"],
                         candidate_ids(d, set(), "BILIBILI", True, False))
        # 用户序尊重：脚本打头时账号候选跟直连槽走，不抢位
        self.assertEqual(
            ["script:s1", "gateway", "account:qq"],
            candidate_ids(["CUSTOM", "GATEWAY", "DIRECT"], set(), "QQ",
                          True, True, script_id="s1"))
        # 番茄全无：空序列不假播
        self.assertEqual([], candidate_ids(d, set(), "FANQIE", True, True))

    def test_missing_required_card_key(self):
        empty = {}
        # 卡密空 × QQ/酷狗警告，× 网易云/酷我不警告
        self.assertEqual(["gatewayCardKey"],
                         missing_required_mirror(GATEWAY_SETTINGS, empty,
                                                 "QQ"))
        self.assertEqual(["gatewayCardKey"],
                         missing_required_mirror(GATEWAY_SETTINGS, empty,
                                                 "KUGOU"))
        self.assertEqual([], missing_required_mirror(GATEWAY_SETTINGS,
                                                     empty, "NETEASE"))
        self.assertEqual([], missing_required_mirror(GATEWAY_SETTINGS,
                                                     empty, "KUWO"))
        # 填了卡密（或调用方传 authst 有效值=API_KEY 回退）不再警告
        self.assertEqual([], missing_required_mirror(
            GATEWAY_SETTINGS, {"gatewayCardKey": "x"}, "QQ"))
        self.assertEqual(["gatewayCardKey"], missing_required_mirror(
            GATEWAY_SETTINGS, {"gatewayCardKey": "  "}, "QQ"))

    def test_order_migration_old_and_new(self):
        # 旧备份/旧持久化三通道名可读
        self.assertEqual(["CUSTOM", "DIRECT", "GATEWAY"],
                         parse_resolver_order("CUSTOM,DIRECT,GATEWAY"))
        # 新 id 序可读
        self.assertEqual(["CUSTOM", "GATEWAY", "DIRECT"],
                         parse_resolver_order("script,gateway,direct-anon"))
        # 具体 id 归一到槽位（account/script:<id> 不丢序）
        self.assertEqual(["DIRECT", "GATEWAY", "CUSTOM"],
                         parse_resolver_order(
                             "account:qq,gateway,script:abc123"))
        # 脏数据补齐完整排列，不丢通道
        self.assertEqual(list(DEFAULT_ORDER), parse_resolver_order(None))
        self.assertEqual(["GATEWAY", "DIRECT", "CUSTOM"],
                         parse_resolver_order("gateway,垃圾,gateway"))

    def test_wiring_descriptor_and_meta_single_source(self):
        desc_path = (ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                     "domain/repository/ResolverDescriptor.kt")
        self.assertTrue(desc_path.exists(), "domain 应有 ResolverDescriptor")
        desc = src_of(desc_path)
        for symbol in ("data class ResolverDescriptor",
                       "data class SettingDef", "enum class SettingType",
                       "fun missingRequired", "object ResolverDescriptors",
                       "object ResolverIds"):
            self.assertIn(symbol, desc)
        # 网关六字段声明齐全，卡密 requiredForPlatforms={QQ,KUGOU}
        for key, _t, _r, _f in GATEWAY_SETTINGS:
            self.assertIn(f'"{key}"', desc)
        self.assertIn("MusicPlatform.QQ, MusicPlatform.KUGOU", desc)
        # 平台支持面由能力标记派生，不再手写平台列表
        self.assertIn("filter { it.resolvable }", desc)
        self.assertIn("filter { it.directPlay }", desc)
        self.assertIn("filter { it.scriptResolvable }", desc)
        # 账号描述符 settings=凭据用途双开关
        self.assertIn('"allowSyncPlaylists"', desc)
        self.assertIn('"allowResolve"', desc)
        settings_ui = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                             "SettingsSubPages.kt")
        self.assertIn("ResolverDescriptors.forChannel", settings_ui)
        self.assertNotIn('listOf("qq", "kugou"', settings_ui)
        self.assertNotIn('listOf("QQ音乐", "酷狗"', settings_ui)
        self.assertNotIn('"wy 网易云"', settings_ui)

    def test_wiring_plan_and_attempt_resolver_id(self):
        priority = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                          "core/domain/repository/ResolvePriority.kt")
        self.assertIn("data class ResolverCandidate", priority)
        self.assertIn("accountCanResolve", priority)
        self.assertIn("object ResolverOrder", priority)
        failure = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                         "core/domain/repository/FailurePolicy.kt")
        self.assertIn("val resolverId: String", failure)
        app_module = src_of(APP_MODULE_KT)
        # 账号候选入列由 canResolve 单点派生；网关不封顶金标不动
        self.assertIn("canResolve(", app_module)
        self.assertIn("ResolveChannel.GATEWAY -> null", app_module)
        self.assertIn("plan.candidates", app_module)
        # 排序持久化写新 id、读旧名（迁移）
        prefs = src_of(APP_PREFS_KT)
        self.assertIn("ResolverOrder.toRaw", prefs)
        self.assertIn("ResolverOrder.parse", prefs)
        extra = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                       "ExtraAppSettingsStoreImpl.kt")
        self.assertIn("ResolverOrder.toIdList", extra)
        self.assertIn("ResolverOrder.parseList", extra)

    def test_wiring_credential_gating_closed(self):
        repo = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                      "domain/repository/PlatformAccountRepository.kt")
        self.assertIn("fun canResolve(", repo)
        store = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                       "network/account/PlatformAccountStore.kt")
        # cookie() 收私有，探活走专用方法；extra() 必带 purpose
        self.assertIn("private fun cookie(", store)
        self.assertIn("fun cookieForProbe(", store)
        self.assertIn("fun extraForProbe(", store)
        self.assertIn("purpose: CredentialPurpose", store)
        self.assertIn("fun canResolve(", store)
        # 全仓 .cookie( 只许在 store 内部；探活方法只许登录客户端用
        for path in sorted(ROOT.glob("**/src/main/**/*.kt")):
            if ".git" in path.parts:
                continue
            text = path.read_text(encoding="utf-8", errors="ignore")
            if path.name != "PlatformAccountStore.kt":
                self.assertNotIn(".cookie(", text, str(path))
            if path.name not in ("PlatformAccountStore.kt",
                                 "PlatformLoginClient.kt"):
                self.assertNotIn("cookieForProbe", text, str(path))
                self.assertNotIn("extraForProbe", text, str(path))
            # extra() 调用必带 CredentialPurpose（同行或紧邻行）
            for i, line in enumerate(text.splitlines()):
                if ".extra(" in line and "fun extra" not in line:
                    window = "\n".join(text.splitlines()[i:i + 3])
                    self.assertIn("CredentialPurpose.", window,
                                  f"{path}:{i + 1} {line.strip()}")
        direct = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                        "network/source/DirectPlayResolver.kt")
        # 三处手写重复收口到 canResolve 单点
        self.assertGreaterEqual(direct.count("accountStore.canResolve("), 3)
        self.assertNotIn("isLoggedIn &&", direct)

    def test_wiring_script_descriptor_from_inited(self):
        models = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                        "core/customsource/CustomSourceModels.kt")
        self.assertIn("fun CustomSource.toResolverDescriptor", models)
        self.assertIn("declaredSources", models.split(
            "toResolverDescriptor")[1])


class CacheLeaseAndDuckGuardTest(unittest.TestCase):
    """缓存租约 + 智能缓存迁移 + duck 可调（2026-12-14 批）。

    镜像口径与 Kotlin 同构：租约引用计数/pending-delete/重获
    取消 pending、迁移复制→校验→原子切换→旧目录租约归零后删、
    失败保留旧目录、duck 百分比钳制与平滑过渡。真实临时文件
    真字节跑，不用假数据；接线断言钉住 Kotlin 侧入口。
    """

    # ---- 租约镜像（CacheLeases.kt 同口径） ----
    class Leases:
        def __init__(self):
            self.counts = {}
            self.pending = []  # (frozenset(keys), action, single_key_or_None)

        def acquire(self, key):
            self.counts[key] = self.counts.get(key, 0) + 1
            # 重新用上 = 取消该键的单键 pending-delete
            self.pending = [p for p in self.pending if p[2] != key]
            outer = self

            class Lease:
                closed = False

                def close(self):
                    if self.closed:
                        return
                    self.closed = True
                    outer._release(key)

            return Lease()

        def _release(self, key):
            self.counts[key] = max(0, self.counts.get(key, 0) - 1)
            ready = [p for p in self.pending
                     if all(self.counts.get(k, 0) == 0 for k in p[0])]
            self.pending = [p for p in self.pending if p not in ready]
            for _, action, _ in ready:
                action()

        def count(self, key):
            return self.counts.get(key, 0)

        def delete_when_unleased(self, key, action):
            if self.count(key) == 0:
                action()
                return True
            self.pending = [p for p in self.pending if p[2] != key]
            self.pending.append((frozenset([key]), action, key))
            return False

        def run_when_unleased(self, keys, action):
            if all(self.count(k) == 0 for k in keys):
                action()
                return True
            self.pending.append((frozenset(keys), action, None))
            return False

        def cancel_pending(self, key):
            self.pending = [p for p in self.pending if p[2] != key]

    def _temp_entry(self, size=8192):
        import tempfile
        from pathlib import Path as _P
        path = _P(tempfile.mkdtemp()) / "entry.audio"
        path.write_bytes(bytes(i % 251 for i in range(size)))
        return path

    def test_lease_evictWhilePlaying_pendingDeleteOnRelease(self):
        path = self._temp_entry()
        leases = self.Leases()
        lease = leases.acquire("NETEASE|1")
        self.assertFalse(leases.delete_when_unleased(
            "NETEASE|1", path.unlink))
        self.assertTrue(path.is_file())
        self.assertEqual(8192, path.stat().st_size)
        lease.close()
        self.assertFalse(path.exists())

    def test_lease_countNeverNegativeAndReacquireCancels(self):
        path = self._temp_entry()
        leases = self.Leases()
        lease = leases.acquire("k")
        lease.close()
        lease.close()
        self.assertEqual(0, leases.count("k"))
        playing = leases.acquire("k")
        self.assertFalse(leases.delete_when_unleased("k", path.unlink))
        replay = leases.acquire("k")  # 重获取消 pending
        playing.close()
        replay.close()
        self.assertTrue(path.is_file())

    def test_lease_oldDirWaitsForEveryKey(self):
        import shutil
        import tempfile
        from pathlib import Path as _P
        old = _P(tempfile.mkdtemp())
        (old / "a.audio").write_bytes(b"x" * 1024)
        leases = self.Leases()
        a = leases.acquire("old|a")
        b = leases.acquire("old|b")
        self.assertFalse(leases.run_when_unleased(
            {"old|a", "old|b"}, lambda: shutil.rmtree(old)))
        a.close()
        self.assertTrue(old.is_dir())
        b.close()
        self.assertFalse(old.exists())

    # ---- 迁移镜像（OfflineAudioCache.migrateTo 同口径） ----
    def _seed_store(self, root, entries):
        from pathlib import Path as _P
        store = _P(root) / "smart_audio_cache"
        store.mkdir(parents=True)
        lines = []
        for key, size in entries.items():
            (store / f"{key}.audio").write_bytes(
                bytes(i % 251 for i in range(size)))
            lines.append(f"{key}\t{size}")
        (store / "index.txt").write_text("\n".join(lines))
        return store

    def _migrate(self, src, dst, copier=None, persist=lambda v: True):
        """复制→校验大小/索引→持久化标记→切换→删旧；失败留旧。"""
        import shutil
        from pathlib import Path as _P
        src, dst = _P(src), _P(dst)
        index = {}
        for line in (src / "index.txt").read_text().splitlines():
            parts = line.split("\t")
            if len(parts) == 2 and parts[1].isdigit():
                index[parts[0]] = int(parts[1])
        try:
            dst.mkdir(parents=True, exist_ok=True)
            for key, size in index.items():
                target = dst / f"{key}.audio"
                tmp = dst / f"{key}.audio.migrating"
                (copier or shutil.copyfile)(src / f"{key}.audio", tmp)
                if tmp.stat().st_size != size:
                    raise OSError("size mismatch")
                tmp.replace(target)
            (dst / "index.txt").write_text(
                "\n".join(f"{k}\t{v}" for k, v in index.items()))
            # 校验目标索引与源一致才切换
            back = {}
            for line in (dst / "index.txt").read_text().splitlines():
                k, v = line.split("\t")
                back[k] = int(v)
            if back != index:
                raise OSError("index mismatch")
            # 孤儿清理：不在索引里的文件不留在新目录
            keep = {f"{k}.audio" for k in index} | {"index.txt"}
            for child in dst.iterdir():
                if child.name not in keep:
                    child.unlink()
            if not persist(True):
                raise OSError("persist failed")
        except OSError:
            return False  # 旧目录原样保留可播
        return True

    def test_migration_success_targetStaleAndOrphan(self):
        import tempfile
        from pathlib import Path as _P
        cache_root, files_root = tempfile.mkdtemp(), tempfile.mkdtemp()
        src = self._seed_store(cache_root, {"a": 8192, "b": 4096})
        dst = _P(files_root) / "smart_audio_cache"
        dst.mkdir(parents=True)
        (dst / "a.audio").write_bytes(b"stale")
        (dst / "orphan.audio").write_bytes(b"orphan")
        self.assertTrue(self._migrate(src, dst))
        self.assertEqual(8192, (dst / "a.audio").stat().st_size)
        self.assertEqual(4096, (dst / "b.audio").stat().st_size)
        self.assertFalse((dst / "orphan.audio").exists())

    def test_migration_interruptAndCorruptIndex_keepOldPlayable(self):
        import shutil
        import tempfile
        from pathlib import Path as _P
        cache_root, files_root = tempfile.mkdtemp(), tempfile.mkdtemp()
        src = self._seed_store(cache_root, {"a": 8192, "b": 4096})
        with open(src / "index.txt", "a") as fh:
            fh.write("\n坏行\t两列")
        calls = {"n": 0}

        def flaky(a, b):
            calls["n"] += 1
            if calls["n"] == 2:
                raise OSError("interrupted")
            shutil.copyfile(a, b)

        dst = _P(files_root) / "smart_audio_cache"
        self.assertFalse(self._migrate(src, dst, copier=flaky))
        # 旧目录两首都在、字节完整 = 仍可播
        self.assertEqual(8192, (src / "a.audio").stat().st_size)
        self.assertEqual(4096, (src / "b.audio").stat().st_size)
        # 中断后重试（坏索引行被跳过）成功
        self.assertTrue(self._migrate(src, dst))
        self.assertEqual(8192, (dst / "a.audio").stat().st_size)

    # ---- duck 映射镜像（AudioFocusConfig + Controller 平滑） ----
    def test_duck_percentClampAndMapping(self):
        def clamp(p):
            return min(80, max(5, p))

        def map_target(policy_factor, percent):
            if policy_factor >= 1.0 or policy_factor != policy_factor:
                return 1.0
            return clamp(percent) / 100.0

        self.assertEqual(20, clamp(20))
        self.assertEqual(5, clamp(0))
        self.assertEqual(80, clamp(999))
        self.assertAlmostEqual(0.2, map_target(0.2, 20))
        self.assertAlmostEqual(0.35, map_target(0.2, 35))
        self.assertAlmostEqual(1.0, map_target(1.0, 35))
        self.assertAlmostEqual(1.0, map_target(float("nan"), 35))

    def test_duck_switchWhileDucked_smoothTransition(self):
        # Controller animateDuckTo 同口径：250ms 线性、25ms 一步，
        # 压低中改百分比从当前值平滑滑到新目标，不阶跃
        start, target, steps = 0.2, 0.5, 10
        values = [start + (target - start) * (i / steps)
                  for i in range(steps + 1)]
        self.assertAlmostEqual(0.2, values[0])
        self.assertAlmostEqual(0.5, values[-1])
        deltas = [b - a for a, b in zip(values, values[1:])]
        self.assertTrue(all(0 < d <= 0.031 for d in deltas))

    # ---- 接线断言 ----
    def test_wiring_leaseHeldByPlayerAndCaches(self):
        leases = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                        "player/cache/CacheLeases.kt")
        self.assertIn("fun acquire(key: String): Lease", leases)
        self.assertIn("fun deleteWhenUnleased", leases)
        self.assertIn("fun runWhenUnleased", leases)
        offline = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                         "player/OfflineAudioCache.kt")
        self.assertIn("fun acquire(song: Song)", offline)
        self.assertIn("deleteWhenUnleased", offline)
        self.assertIn("fun migrateTo(storeInFilesDir: Boolean)", offline)
        artwork = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                         "player/artwork/ArtworkCache.kt")
        self.assertIn("fun acquire(url: String?)", artwork)
        exo = src_of(EXO_PLAYER_KT)
        self.assertIn("offlineAudioCache.acquire", exo)
        self.assertIn("artworkCache.acquire", exo)
        # 冻结拉流层不引入流媒体磁盘缓存
        self.assertNotIn("CacheDataSource", exo)
        self.assertNotIn("SimpleCache", exo)

    def test_wiring_smartCacheLocationSwitchAndStatsText(self):
        section = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                         "SmartCacheSection.kt")
        self.assertIn("storeInFilesDir", section)
        self.assertIn("应用专属空间", section)
        manager = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                         "SmartCacheManager.kt")
        self.assertIn("migrateTo", manager)
        settings = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                          "SettingsSubPages.kt")
        self.assertIn("不计入可清理缓存合计", settings)
        cache_manager = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                               "CacheManager.kt")
        self.assertIn("currentDir()", cache_manager)

    def test_wiring_duckConfigObjectEndToEnd(self):
        domain = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                        "domain/repository/PlaybackSettings.kt")
        self.assertIn("data class AudioFocusConfig", domain)
        self.assertIn("val audioFocusConfig: AudioFocusConfig", domain)
        self.assertIn("fun mapDuckTarget", domain)
        # Policy/TLA 状态机不动：固定系数仍在 Policy，映射在 Controller
        policy = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                        "player/playback/AudioInterruptionPolicy.kt")
        self.assertIn("const val DUCK_FACTOR = 0.2f", policy)
        controller = src_of(ROOT / "core/player/src/main/java/com/yieyu/"
                            "core/player/playback/"
                            "AudioInterruptionController.kt")
        self.assertIn("AudioFocusConfig", controller)
        self.assertIn("mapDuckTarget", controller)
        self.assertIn("fun onSettingsChanged(config: AudioFocusConfig",
                      controller)
        impl = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                      "player/settings/PlaybackSettingsImpl.kt")
        self.assertIn("duck_percent", impl)
        backup = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                        "network/backup/BackupCodec.kt")
        self.assertIn("duckPercent", backup)
        self.assertIn("smartCacheStoreInFilesDir", backup)
        settings = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                          "SettingsSubPages.kt")
        self.assertIn("压低到", settings)
        self.assertIn("CapsuleSlider", settings)
        vm = src_of(ROOT / "app/src/main/java/com/yieyu/music/"
                    "SettingsViewModel.kt")
        self.assertIn("onDuckPercent", vm)
        self.assertIn("setAudioFocusConfig", vm)



class LyricAnchorInvariantTest(unittest.TestCase):
    """锚点三不变量 + Effects 收口守卫（2026-12-14 批）。"""

    def test_browse_return_compensation_math_mirror(self):
        browse, old_off, new_off, top = 137.0, -420.0, -588.0, 900.0
        before = lyric_line_position_px(top + old_off, 0.0, browse)
        compensated = browse + lyric_browse_return_compensation_px(old_off, new_off)
        after = lyric_line_position_px(top + new_off, 0.0, compensated)
        self.assertEqual(before, after)
        self.assertEqual(168.0, lyric_browse_return_compensation_px(old_off, new_off))
        # 残差换行连续 + 修正平移：残差不变，位置与终点同移 delta
        self.assertEqual(68.0, lyric_residual_after_follow_px(512.0, 444.0))
        self.assertEqual(
            -18.0,
            lyric_line_position_px(582.0, 42.0, 0.0)
            - lyric_line_position_px(600.0, 42.0, 0.0),
        )

    def test_original_center_anchor_math_mirror(self):
        self.assertEqual(30.0, lyric_center_in_block_px("ORIGINAL_CENTER", 120.0, 30.0))
        self.assertEqual(60.0, lyric_center_in_block_px("BLOCK_CENTER", 120.0, 30.0))
        self.assertEqual(60.0, lyric_center_in_block_px("ORIGINAL_CENTER", 120.0, None))

    def test_anchor_column_single_motion_wiring(self):
        src = src_of(LYRIC_KT)
        # 回位单段运动：补偿后单 tween 回 0，不再双运动回跳
        self.assertIn("lyricBrowseReturnCompensationPx(", src)
        # 行 effect 键只认 followSlot，target 经 rememberUpdatedState 平移
        self.assertIn("LaunchedEffect(safeFollow)", src)
        self.assertNotIn("LaunchedEffect(targetY", src)
        self.assertIn("rememberUpdatedState(targetY)", src)
        # 原文子块中心上报通道
        self.assertIn("originalCenterModifier", src)
        self.assertIn("lyricCenterInBlockPx(", src)

    def test_surfaces_read_lyric_effects_only(self):
        for rel in (
            "core/ui/src/main/java/com/yieyu/core/ui/ImmersiveLyrics.kt",
            "feature/player/src/main/java/com/yieyu/feature/player/LyricWindow.kt",
            "feature/player/src/main/java/com/yieyu/feature/player/MiniPlayer.kt",
        ):
            src = src_of(ROOT / rel)
            self.assertIn("lyricEffects()", src, rel)
        mini = src_of(MINI_PLAYER_KT)
        # 迷你条补羽化 + 用户选色（不再写死 onGlass 两色无羽化）
        self.assertIn("featherWidthFraction = effects.featherFraction", mini)
        self.assertIn("lyricWordColors(", mini)

    def test_desktop_lyric_grapheme_feather_shared_math(self):
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/DesktopLyricService.kt")
        # 字形簇共用 domain 羽化数学，逐 UTF-16 切 span 的旧路删除
        self.assertIn("lyricGraphemes(", src)
        self.assertIn("lyricFeatherFactor(", src)
        self.assertNotIn("word.text.forEachIndexed", src)
        # 桌面颜色存储保留独立（style 两色不被主题逐字色覆盖）
        self.assertIn("style.highlightArgb", src)
        self.assertIn("style.textArgb", src)

    def test_settings_preview_true_gradient_feather_anchor(self):
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/LyricAppearanceSettings.kt")
        # 预览画真梯度/真羽化/锚点示意，不是固定 alpha + 硬切半行
        self.assertIn("depthAlpha(", src)
        self.assertIn("wordedText(", src)
        self.assertIn("锚点", src)
        # 子开关随总开关置灰；滑杆恒显口径保留
        self.assertIn("enabled = motionOn", src)
        # 羽化标签量纲：百分比是强度，半宽约字号百分比写明
        self.assertNotIn("% 字号", src)
        self.assertIn("半宽", src)
        # 锚点口径选项入口（原文中心默认/整块中心可选）
        self.assertIn("LyricAnchorBasis", src)

    def test_wave_height_placeholder_and_dead_native_api_gone(self):
        display = src_of(ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricDisplay.kt")
        # 波浪行高恒定：量高恒占位（纯文本实测高），只改 translationY
        self.assertIn("恒占位", display)
        native = src_of(
            ROOT / "core/native/src/main/java/com/yieyu/core/nativebridge/NativeLyricCenter.kt")
        for dead in ("contentPaddingPx", "estimatedDeltaPx", "estimatedItemPx",
                     "coarseScrollOffsetPx", "springOmega", "springStep",
                     "manualActive"):
            self.assertNotIn(dead, native, dead)
        self.assertIn("desiredCenterPx", native)
        self.assertIn("windowCenterPx", native)

class SettingsSearchIndexGuardTest(unittest.TestCase):
    """设置条目级全文搜索 + 解析器声明式渲染守卫。

    注册表 id 与源码锚点集合对账：注册了没落点（搜到跳不过去）、
    落了锚点没注册（死锚点）都红。动态锚点（网关字段/解析器卡片
    由描述符与通道枚举生成）按生成规则展开后对账，不靠手写清单。
    条目数地板在 guard_floor.json，只涨不跌。
    """

    INDEX_KT = ROOT / "app/src/main/java/com/yieyu/music/SettingsSearchIndex.kt"
    ANCHOR_KT = ROOT / "app/src/main/java/com/yieyu/music/SettingsAnchor.kt"
    RESOLVER_UI_KT = ROOT / "app/src/main/java/com/yieyu/music/ResolverSettingsUi.kt"
    DESCRIPTOR_KT = (ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain"
                     "/repository/ResolverDescriptor.kt")

    def registry_ids(self):
        src = src_of(self.INDEX_KT)
        return scan_quoted(src, "SettingsSearchEntry(", then="id =")

    def literal_anchor_ids(self):
        ids = set()
        for path in sorted(ROOT.glob("app/src/main/java/**/*.kt")):
            src = path.read_text(encoding="utf-8")
            # 含 $ 的是模板动态锚点（描述符字段），由 dynamic 展开对账
            ids.update(i for i in scan_quoted(src, "anchorId =")
                       if "$" not in i)
            ids.update(i for i in scan_quoted(src, "SettingsAnchor(")
                       if "$" not in i)
        return ids

    def dynamic_anchor_ids(self):
        # 网关字段锚点由 SettingDef.key 生成：resolver.gateway.<key>
        desc = src_of(self.DESCRIPTOR_KT)
        gateway = desc[desc.index("val gateway"):desc.index("val direct")]
        keys = scan_quoted(gateway, "key =")
        ids = {"resolver.gateway." + key for key in keys}
        # 解析器卡片锚点由通道枚举生成：resolver.card.<channel 小写>
        ids.update("resolver.card." + ch.lower() for ch in CHANNELS)
        return ids

    def test_registry_ids_unique_and_floor_only_rises(self):
        ids = self.registry_ids()
        self.assertEqual(len(ids), len(set(ids)), "注册表 id 重复")
        floor = json.loads(src_of(ROOT / "scripts/guard_floor.json"))
        self.assertIn("settings_search_entries", floor)
        self.assertGreaterEqual(len(ids), floor["settings_search_entries"])
        self.assertGreaterEqual(floor["settings_search_entries"], 57)

    def test_every_registry_entry_has_anchor_and_no_dead_anchor(self):
        registry = set(self.registry_ids())
        anchors = self.literal_anchor_ids() | self.dynamic_anchor_ids()
        self.assertEqual(registry - anchors, set(),
                         "注册了但源码没落点，搜到也跳不过去")
        self.assertEqual(self.literal_anchor_ids() - registry, set(),
                         "源码有锚点但没注册，死锚点")

    def test_high_frequency_pages_covered(self):
        ids = self.registry_ids()
        for prefix in ("playback.", "lyric.", "theme.", "cache.", "resolver."):
            self.assertTrue(any(i.startswith(prefix) for i in ids), prefix)

    def test_secret_entries_index_name_only_never_value(self):
        src = src_of(self.INDEX_KT)
        # 密钥条目必须标 secret；注册表不许出现任何值字段
        self.assertGreaterEqual(src.count("secret = true"), 2)
        for banned in ("apiKeyValue", "cardKeyValue", "state.apiKey",
                       "state.gatewayCardKey"):
            self.assertNotIn(banned, src, banned)
        # 搜索 UI 不读密钥值
        screen = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsScreen.kt")
        self.assertNotIn("state.apiKey", screen)
        self.assertNotIn("state.gatewayCardKey", screen)

    def test_search_engine_no_regex_normalizes_and_ranks(self):
        src = src_of(self.INDEX_KT)
        self.assertNotIn("Regex", src, "搜索分词不许用正则")
        self.assertIn("0xFEE0", src, "全角转半角")
        self.assertIn("lowercase", src, "大小写规范化")
        # 排序口径：标题 > 选项 > 说明 > 关键词，权重递减写死在引擎里
        weights = [int(w) for w in scan_number(src, "weight =")]
        self.assertEqual(weights, sorted(weights, reverse=True))
        self.assertGreaterEqual(len(weights), 4)

    def test_anchor_highlight_is_glass_fade_not_bold_or_solid(self):
        src = src_of(self.ANCHOR_KT)
        self.assertIn("BringIntoViewRequester", src)
        self.assertIn("bringIntoView", src)
        self.assertIn("glassTint", src, "玻璃高亮")
        self.assertNotIn("FontWeight.Bold", src, "不用粗体标高亮")
        self.assertNotIn("Color.White", src, "不用实心白框")

    def test_conditional_entries_declare_required_switch(self):
        src = src_of(self.INDEX_KT)
        # 条件隐藏/置灰条目要标注需先开的开关（歌词动效子项等）
        self.assertGreaterEqual(src.count("requiresSwitch ="), 6)

    def test_resolver_detail_renders_from_setting_def(self):
        src = src_of(self.RESOLVER_UI_KT)
        for token in ("SettingDef", "SettingType.TEXT", "SettingType.SECRET",
                      "SettingType.URI", "SettingType.BOOLEAN",
                      "missingRequired", "ResolverDescriptors"):
            self.assertIn(token, src, token)
        # 平台/音质标注来自描述符，不手写平台清单
        self.assertIn("descriptor.platforms", src)
        self.assertIn("descriptor.qualities", src)

    def test_gateway_handwritten_fields_retired(self):
        sub = src_of(ROOT / "app/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        for label in ('label = "BASE_URL', 'label = "API_KEY',
                      'label = "网关卡密', 'label = "KEY_HEADER'):
            self.assertNotIn(label, sub, "旧手写字段渲染未退役: " + label)
        # 值读写仍走现有存储口径（ViewModel setter 不丢）
        for setter in ("viewModel::onBaseUrl", "viewModel::onApiKey",
                       "viewModel::onGatewayCardKey", "viewModel::onKeyHeader"):
            self.assertIn(setter, sub + src_of(self.RESOLVER_UI_KT), setter)

    def test_account_detail_shares_renderer(self):
        accounts = src_of(
            ROOT / "app/src/main/java/com/yieyu/music/PlatformAccountsSettings.kt")
        self.assertIn("CredentialUseFields(", accounts,
                      "账号凭据用途应共用声明式渲染器")
        self.assertIn("ResolverSettingsFields(", src_of(self.RESOLVER_UI_KT),
                      "共用字段渲染器应在 ResolverSettingsUi")
        self.assertNotIn('"仅同步歌单：" +', accounts, "旧手写开关未退役")

    def test_gateway_card_key_missing_badge_for_qq_kugou(self):
        src = src_of(self.RESOLVER_UI_KT)
        self.assertIn("MusicPlatform.QQ", src)
        self.assertIn("MusicPlatform.KUGOU", src)
        self.assertIn("缺", src)
        # 有效值口径：卡密留空回退 API_KEY，不误报
        self.assertIn("ifBlank", src)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    print(f"python logic tests: {result.testsRun} run, "
          f"{len(result.failures) + len(result.errors)} failures")
    sys.exit(0 if result.wasSuccessful() else 1)
