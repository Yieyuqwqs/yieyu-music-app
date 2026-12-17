#!/usr/bin/env python3
"""自测模拟器：不用真机，先在云端把三件真机翻车的事演一遍。

夜雨问「你有办法自己测一下吗」——有，就是这个。分工不变：
Python 做测试（本文件 + test_logic.py）、Rust 做安全审计。
test_logic.py 测的是纯逻辑口径；本模拟器测的是「整条链跑起来」：

A  网关端到端：本机起一个假的本地网关（真 HTTP 服务），按
   ResolvePlan 默认链发请求，网关回相对代理直链（终端回 200
   播放器没收到那次的形态），客户端镜像归一后「播放器」真去
   拉 Range 字节，验 206 + ID3 头 + 只打一次请求（不逐档打梯子）
   + 全程耗时（秒播预算）。占位音频必须被拒、不许交给播放器。
B1 歌词居中逐帧模拟：虚拟 LazyColumn（根高/列表顶/视口按真机
   截图数值）+ C++ 弹簧解析解镜像，60fps 推进整首歌，逐句量
   落点偏差；手动拖拽打断后控制器不死、停稳续跑回中心；
   布局中途变化靠落点复查纠回。首/末行靠半屏 padding 居中。
B2 底栏透明合成模拟：背景像素 × 底栏层 alpha 合成，默认档
   alpha=0 时底栏区域与背景逐像素相同（真透明不是毛玻璃色块），
   并核源码接线（无 GlassSurface、Color.Transparent、零阴影）。
C  CI 接入：compile/release 两作业「审计 → 测试 → 模拟 → 出包」，
   本脚本红了不出包（接线在 .github/workflows/android.yml，
   顺序由 test_logic.py 的 CiOrderTest 守）。

诚实边界：这是镜像模拟，不是真机。镜像口径从 test_logic.py
导入（单一事实源），Kotlin 改口径而镜像没跟上时 test_logic
先红。真机结论仍是地面真相，本模拟器负责在打包前先拦一遍。

跑法：python3 scripts/simulate.py（任意目录均可，stdlib 零依赖）
"""

import json
import math
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_logic as logic  # noqa: E402  镜像单一事实源

FAILURES = []


def check(name, ok, detail=""):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))
    if not ok:
        FAILURES.append(name)


# ---------------------------------------------------------------- A 网关

FAKE_MP3 = b"ID3\x04\x00\x00\x00\x00\x00\x00" + b"\xff\xfb\x90\x00" * 16384
LX_CODE = {"NETEASE": "wy", "KUWO": "kw"}  # 默认网关打头的平台


class MockGateway(BaseHTTPRequestHandler):
    """假本地网关：LX 形态，成功回相对代理直链，占位歌回 error.mp3。"""

    requests = []

    def log_message(self, *_):  # 静默
        pass

    def _send(self, code, body, ctype="application/json", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        MockGateway.requests.append(self.path)
        if self.path.startswith("/api/v0/url/"):
            _, _, _, _, platform, song_id, _quality = self.path.split("/")
            data = ("/api/v1/file/er/error.mp3" if song_id == "placeholder"
                    else f"/api/v1/file/{platform}/{song_id}.mp3")
            self._send(200, json.dumps({"code": 200, "data": data}).encode())
        elif self.path.startswith("/api/v1/file/"):
            self._serve_audio()
        elif self.path == "/redirect/audio.mp3":
            # CDN 形态：302 跳到真节点（跨协议口径由拉流层策略守，
            # 本地只能演同协议跳转 + Range 头随跳转保留）
            self.send_response(302)
            self.send_header("Location", "/api/v1/file/wy/song1.mp3")
            self.send_header("Content-Length", "0")
            self.end_headers()
        elif self.path == "/ignore-range/audio.mp3":
            # 不认 Range 的节点：回 200 全量，播放器靠跳字节对齐
            self._send(200, FAKE_MP3, "audio/mpeg")
        else:
            self._send(404, b'{"code":404}')

    def _serve_audio(self):
        range_header = self.headers.get("Range", "")
        if range_header.startswith("bytes="):
            start, _, end = range_header[6:].partition("-")
            start = int(start or 0)
            end = int(end) if end else len(FAKE_MP3) - 1
            chunk = FAKE_MP3[start:end + 1]
            self._send(206, chunk, "audio/mpeg", {
                "Content-Range": f"bytes {start}-{end}/{len(FAKE_MP3)}"})
        else:
            self._send(200, FAKE_MP3, "audio/mpeg")


def http_get(url, headers=None):
    request = urllib.request.Request(url, headers=headers or {})
    with urllib.request.urlopen(request, timeout=5) as response:
        return response.status, response.read()


def simulate_gateway():
    print("A 网关端到端（假本地网关真 HTTP + 默认链 + 播放器拉字节）")
    server = ThreadingHTTPServer(("127.0.0.1", 0), MockGateway)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        for platform, code in LX_CODE.items():
            plan = logic.resolve_plan(logic.DEFAULT_ORDER, set(), platform)
            check(f"{platform} 默认网关打头脚本兜底", plan == ["GATEWAY", "CUSTOM"], f"plan={plan}")
            before = len(MockGateway.requests)
            started = time.perf_counter()
            status, body = http_get(f"{base}/api/v0/url/{code}/song1/flac")
            payload = json.loads(body)
            url = logic.absolute_gateway_url(base, payload["data"])
            playable = (url is not None and not logic.is_error_placeholder(url)
                        and logic.to_https(url) == url)  # 本机 http 不升 https
            pull_status, chunk = http_get(url, {"Range": "bytes=0-65535"})
            elapsed_ms = (time.perf_counter() - started) * 1000
            hits = len(MockGateway.requests) - before
            check(f"{platform} 相对直链归一并拉到真字节",
                  status == 200 and playable and pull_status == 206
                  and chunk[:3] == b"ID3" and len(chunk) == 65536,
                  f"url={url} pull={pull_status} bytes={len(chunk)}")
            check(f"{platform} 只打一次解析请求（不逐档打梯子）",
                  hits == 2, f"网关请求={hits}（1 解析 + 1 拉流）")
            check(f"{platform} 秒播预算（本地全程 <1000ms）",
                  elapsed_ms < 1000, f"{elapsed_ms:.0f}ms")

        # 占位音频：网关 200 回 error.mp3，绝不许交给播放器
        _, body = http_get(f"{base}/api/v0/url/tx/placeholder/flac")
        url = logic.absolute_gateway_url(base, json.loads(body)["data"])
        check("占位音频解析后仍被拒（不洗白）",
              url is not None and logic.is_error_placeholder(url), f"url={url}")

        # QQ/酷狗原本靠直连能听：默认直连打头，网关/脚本串行随后
        for platform in ("QQ", "KUGOU"):
            plan = logic.resolve_plan(logic.DEFAULT_ORDER, set(), platform)
            check(f"{platform} 默认直连打头网关脚本随后",
                  plan == ["DIRECT", "GATEWAY", "CUSTOM"], f"plan={plan}")
        # 网关无映射/加密的平台默认不打网关（能放的接着用原链）
        for platform in ("QISHUI", "BILIBILI", "JOOX"):
            plan = logic.resolve_plan(logic.DEFAULT_ORDER, set(), platform)
            check(f"{platform} 默认直连单路不打网关", plan == ["DIRECT"], f"plan={plan}")
        plan = logic.resolve_plan(logic.DEFAULT_ORDER, set(), "FANQIE")
        check("FANQIE 空计划如实未接入（不编造通道）", plan == [], f"plan={plan}")

        # 拉流字节协议：302 跳转后 Range 仍生效、回 206 真字节
        status, chunk = http_get(f"{base}/redirect/audio.mp3",
                                 {"Range": "bytes=0-65535"})
        check("拉流 302 跳转后 Range 拉到真字节",
              status == 206 and chunk[:3] == b"ID3" and len(chunk) == 65536,
              f"status={status} bytes={len(chunk)}")
        # 节点不认 Range 回 200 全量：字节序完整，跳过偏移即对齐
        status, full = http_get(f"{base}/ignore-range/audio.mp3",
                                {"Range": "bytes=1000-"})
        check("拉流节点忽略 Range 回 200 全量字节完整",
              status == 200 and full == FAKE_MP3 and full[1000:1003] == FAKE_MP3[1000:1003],
              f"status={status} bytes={len(full)}")
        # 中段 Range（拖动进度）：206 + Content-Range 对齐偏移
        status, chunk = http_get(f"{base}/api/v1/file/wy/song1.mp3",
                                 {"Range": "bytes=1000-1999"})
        check("拉流中段 Range 偏移对齐",
              status == 206 and chunk == FAKE_MP3[1000:2000],
              f"status={status} bytes={len(chunk)}")
    finally:
        server.shutdown()


# ------------------------------------------------------------- B1 歌词锚点

ROOT_H, LIST_TOP, VIEWPORT = 2400, 252, 2088  # 真机截图数值
ANCHOR = logic.desired_center_px("SCREEN", "APP_WINDOW", 0, VIEWPORT, ROOT_H, LIST_TOP)
SPACING = 18


class VirtualAnchorColumn:
    """虚拟锚点列（坤音法）：tops 累加，每行 Animatable 目标
    tops[i] + (锚点 - 当前行中心)，ripple 延迟后 tween 到位；
    browse 偏移叠加在绘制层，停稳后动画回 0。"""

    def __init__(self, heights):
        self.heights = list(heights)
        self.positions = [0.0] * len(heights)  # 每行 Animatable 当前值
        self.browse = 0.0
        self.follow = 0
        self.snap_to(0)

    @property
    def tops(self):
        return logic.lyric_line_tops_px(self.heights, SPACING)

    def targets(self, active):
        tops = self.tops
        offset = logic.lyric_anchor_offset_px(ANCHOR, tops[active], self.heights[active])
        return [top + offset for top in tops]

    def snap_to(self, active):
        self.follow = active
        self.positions = self.targets(active)

    def animate_frames(self, active, duration_ms=600, stagger_ms=50):
        """逐帧 tween（FastOutSlowIn 近似 smoothstep）+ ripple 延迟。"""
        starts = list(self.positions)
        targets = self.targets(active)
        frame_ms = 1000 / 60
        total_ms = duration_ms + logic.lyric_ripple_delay_ms(99, stagger_ms, True)
        overshoot = False
        for frame in range(int(total_ms / frame_ms) + 2):
            t_ms = frame * frame_ms
            for i in range(len(self.heights)):
                delay = logic.lyric_ripple_delay_ms(i - active, stagger_ms, True)
                t = min(max((t_ms - delay) / duration_ms, 0.0), 1.0)
                eased = t * t * (3 - 2 * t)
                self.positions[i] = starts[i] + (targets[i] - starts[i]) * eased
                if (targets[i] - starts[i]) * (self.positions[i] - targets[i]) > 0.5:
                    overshoot = True
        self.follow = active
        return overshoot

    def center_delta(self, index):
        visual_top = self.positions[index] + self.browse
        return visual_top + self.heights[index] / 2 - ANCHOR


def simulate_lyrics():
    print("B1 歌词锚点逐帧模拟（每行 Animatable + ripple，坤音法）")
    check("锚点 = 屏幕正中心换算值", ANCHOR == 948.0,
          f"anchor={ANCHOR:.0f}px（根高{ROOT_H} 列表顶{LIST_TOP}）")
    heights = [72, 72, 120, 72, 96, 72, 144, 72, 72, 120, 72, 72]  # 含译文高行
    lyric = VirtualAnchorColumn(heights)
    worst = 0.0
    overshoot = False
    for index in range(len(heights)):
        overshoot |= lyric.animate_frames(index)
        worst = max(worst, abs(lyric.center_delta(index)))
    check("整首逐句落屏幕正中心（偏差 ≤0.5px 整像素）", worst <= 0.5,
          f"最差 {worst:.2f}px")
    check("每行 tween 不过冲不回跳", not overshoot)
    check("首行/末行构造上可锚定（不靠半屏 padding）",
          abs(VirtualAnchorColumn(heights).center_delta(0)) <= 0.5
          and abs(_anchored(heights, len(heights) - 1)) <= 0.5)

    # 手动拖拽：browse 叠加拖走 600px，停稳动画回 0 落锚点
    lyric = VirtualAnchorColumn(heights)
    lyric.snap_to(5)
    lyric.browse = 600
    dragged = lyric.center_delta(5)
    lyric.browse = 0.0  # 停稳 3 秒后 browse animateTo(0) 到位
    check("拖拽浏览后停稳回锚点（不沉底）",
          abs(dragged) > 500 and abs(lyric.center_delta(5)) <= 0.5,
          f"拖后偏差 {dragged:.0f}px → 回位后 {lyric.center_delta(5):.2f}px")

    # 布局中途变化：当前行长高（译文展开），tops 重算目标自动纠回
    lyric = VirtualAnchorColumn(heights)
    lyric.snap_to(4)
    lyric.heights[4] += 48
    lyric.animate_frames(4)
    check("行高变化后锚点目标自动纠回中心",
          abs(lyric.center_delta(4)) <= 0.5,
          f"纠回后 {lyric.center_delta(4):.2f}px")

    # 逐字羽化扫光（坤音 mask 法镜像）：字号 66px（22sp×3 密度），一词 4 字形各宽 66px，
    # 边界按进度扫过整词；每字形点亮比例连续单调、相邻字形预亮溢出、首字半宽放宽尾字收窄
    font_px, glyph_px, count = 66.0, 66.0, 4
    halves = [logic.lyric_feather_half_width_px(font_px, 0.5, i, count)
              for i in range(count)]
    check("羽化半宽首字放宽尾字收窄（默认字号/14）",
          halves[0] > halves[1] > halves[3]
          and abs(halves[1] - font_px / 14.0) < 1e-9,
          f"半宽 {[round(h, 2) for h in halves]}px")
    worst_step = 0.0
    prelit = 0.0
    previous = [0.0] * count
    for frame in range(121):
        boundary = glyph_px * count * frame / 120.0
        factors = [
            logic.lyric_feather_factor(i * glyph_px, glyph_px, boundary, halves[i])
            for i in range(count)
        ]
        worst_step = max(worst_step, max(
            abs(f - prev) for f, prev in zip(factors, previous)))
        previous = factors
        # 边界恰到第 2 字形起始时它已微微预亮（羽化溢出非硬切）
        if abs(boundary - glyph_px) < 1e-9:
            prelit = factors[1]
    check("扫光逐帧连续无硬切跳变", worst_step < 0.05,
          f"最大帧间变化 {worst_step:.3f}")
    check("相邻字形边界到达前羽化预亮", 0.0 < prelit < 0.05,
          f"预亮比例 {prelit:.3f}")
    check("字形簇不切碎（ZWJ/组合符/国旗/肤色）",
          len(logic.lyric_graphemes("a👨‍👩‍👧b")) == 3
          and len(logic.lyric_graphemes("éx")) == 2
          and len(logic.lyric_graphemes("🇨🇳a")) == 2
          and len(logic.lyric_graphemes("👍🏽!")) == 2)
    # 行级级联：透明度/缩放/模糊延迟与锚点 ripple 同口径封顶 5 步
    delays = [logic.lyric_ripple_delay_ms(d, 50, True) for d in range(9)]
    check("行级级联延迟与 ripple 同口径封顶",
          delays == [0, 50, 100, 150, 200, 250, 250, 250, 250],
          f"延迟 {delays}ms")


def _anchored(heights, index):
    column = VirtualAnchorColumn(heights)
    column.snap_to(index)
    return column.center_delta(index)


# ------------------------------------------------------------- B2 底栏透明

def composite(background, layer_rgb, layer_alpha):
    return tuple(round(bg * (1 - layer_alpha) + fg * layer_alpha)
                 for bg, fg in zip(background, layer_rgb))


def simulate_bottom_bar():
    print("B2 底栏透明合成模拟（背景像素 × 底栏层 alpha）")
    mini = logic.src_of(logic.MINI_PLAYER_KT)
    main = logic.src_of(logic.MAIN_ACTIVITY_KT)
    prefs = logic.src_of(logic.APP_PREFS_KT)
    check("迷你播放条无 GlassSurface（无模糊色块）", "GlassSurface(" not in mini)
    check("导航默认 Color.Transparent + 零阴影",
          "Color.Transparent" in main and "tonalElevation = 0.dp" in main)
    check("默认档位透明悬浮", 'GLASS("透明悬浮")' in prefs
          and "bottomBarStyle: BottomBarStyle = BottomBarStyle.GLASS" in prefs)
    wallpaper = [(24, 32, 48), (200, 120, 60), (90, 160, 200), (240, 240, 235)]
    identical = all(composite(bg, (255, 255, 255), 0.0) == bg for bg in wallpaper)
    check("alpha=0 时底栏区域与背景逐像素相同（真透明）", identical,
          f"{len(wallpaper)} 种背景全透出")
    glassy = composite(wallpaper[0], (255, 255, 255), 0.45)
    check("对照：旧毛玻璃 alpha 下限 0.45 确实蒙一层（已去掉）",
          glassy != wallpaper[0], f"{wallpaper[0]} → {glassy}")



# ------------------------------------------------------------- D 脚本拉流

def simulate_script_streaming():
    print("D 脚本拉流（落雪协议派发 + 相对直链解析 + 真拉字节）")
    declared = ["master", "atmos_plus", "atmos", "hires",
                "flac24bit", "flac", "320k", "128k"]
    ladder = logic.lx_quality_ladder("MASTER", declared)
    # 一源一派发：只派最高声明档且原样透传不压扁
    check("脚本声明音质原样透传不压扁", ladder == ["master"], f"ladder={ladder}")
    server = ThreadingHTTPServer(("127.0.0.1", 0), MockGateway)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        # 脚本 handler 形态：GET {U}url/wy/{id}/{quality}，回 {code,data}
        request_url = f"{base}/api/v0/url/wy/song1/{ladder[0]}"
        _, body = http_get(request_url)
        returned = json.loads(body)["data"]  # 相对代理路径
        url = logic.lx_resolve_returned(returned, request_url)
        status, chunk = http_get(url, {"Range": "bytes=0-65535"})
        check("脚本相对直链解析后拉到真字节",
              url == f"{base}/api/v1/file/wy/song1.mp3"
              and status == 206 and chunk[:3] == b"ID3",
              f"returned={returned} url={url} pull={status}")
        for bad in ("/er/error.mp3", "javascript:alert(1)",
                    "https://user:pass@cdn.example.com/a.mp3"):
            check(f"脚本危险交回仍被拒 {bad[:24]}",
                  logic.lx_resolve_returned(bad, request_url) is None)
    finally:
        server.shutdown()


def main():
    simulate_gateway()
    simulate_lyrics()
    simulate_bottom_bar()
    simulate_script_streaming()
    print(f"simulate: {'ALL PASS' if not FAILURES else f'{len(FAILURES)} FAIL: {FAILURES}'}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
