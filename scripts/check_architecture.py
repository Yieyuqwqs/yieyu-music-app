#!/usr/bin/env python3
"""架构依赖规则守卫（ARCHITECTURE.md R1-R8，第一批落地）。

读 settings.gradle.kts 的模块表与各模块 build.gradle.kts 的依赖声明对照规则，
违规拖红 CI。守卫比口头保证可信，与 if/正则守卫同一哲学。

已知豁免只许出现在 EXEMPTIONS 里并写明归位批次；豁免对应的违规消失后
本脚本反过来报「豁免已过期」，逼人把豁免删掉，豁免只许缩不许长。
testImplementation 不进 APK、不织生产依赖网，不受 R2/R3 约束。
"""

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# R8：新模块必须先在这里回答一句话职责（预计行数 >= 800 见 ARCHITECTURE.md），
# 没登记的模块直接红，防止模块碎片化重演 core:mvi（生产 77 行）的笑话。
MODULE_DUTIES = {
    ":app": "组装：入口、导航、DI、系统服务挂载",
    ":core:domain": "纯 Kotlin 模型、接口、用例、MVI 契约",
    ":core:network": "平台数据、解析客户端、歌单同步",
    ":core:native": "JNI 与 DSP 引擎",
    ":core:ui": "共享视觉组件、主题、MVI ViewModel 基类",
    ":core:player": "播放引擎实现，对外只露 domain 接口",
    ":core:customsource": "JS 自定义源沙箱（唯一允许 JS 引擎）",
    ":feature:search": "搜索与结果",
    ":feature:player": "播放页与播放相关交互",
}

# (规则, 模块, 目标) -> 理由。目标为 project 路径或库标记 media3/quickjs。
EXEMPTIONS = {
    ("R2", ":core:ui", ":core:native"):
        "歌词居中算法直连 native，第二批改 domain 接口注入后删除",
    ("R6", ":core:ui", ":core:native"):
        "同上，第二批归位",
    ("R6", ":core:ui", "media3"):
        "动态视频壁纸在 AppBackground，第二批迁出 core:ui 后删除",
    ("R7", ":core:ui", "media3"):
        "同上，第二批归位",
    ("R7", ":core:native", "media3"):
        "SpectrumAudioProcessor 是 DSP 桥接的 AudioProcessor 实现，"
        "media3-common 为其接口面；待架构文档裁定归属后收紧",
}

CONFIGS = ("api", "implementation", "compileOnly", "runtimeOnly",
           "testImplementation", "androidTestImplementation", "ksp", "kover")


def modules():
    text = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
    found = []
    for line in text.splitlines():
        stripped = line.strip()
        marker = 'include("'
        pos = stripped.find(marker)
        while pos >= 0:
            start = pos + len(marker)
            end = stripped.find('"', start)
            found.append(stripped[start:end])
            pos = stripped.find(marker, end)
    return found


def dependencies(module):
    path = ROOT / module[1:].replace(":", "/") / "build.gradle.kts"
    deps = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if line.startswith("//"):
            continue
        for config in CONFIGS:
            head = config + "("
            pos = line.find(head)
            while pos >= 0:
                before = line[pos - 1] if pos > 0 else " "
                if before.isalnum() or before == "_":
                    pos = line.find(head, pos + 1)
                    continue
                rest = line[pos + len(head):]
                if rest.startswith('project("'):
                    target = rest[len('project("'):].split('"')[0]
                    deps.append((config, "project", target))
                elif rest.startswith("platform(libs."):
                    deps.append((config, "lib", rest[len("platform("):].split(")")[0]))
                elif rest.startswith("libs."):
                    deps.append((config, "lib", rest.split(")")[0].split(",")[0]))
                pos = line.find(head, pos + 1)
    return deps


def main():
    violations = []
    used_exemptions = set()

    def report(rule, module, target, message):
        key = (rule, module, target)
        if key in EXEMPTIONS:
            used_exemptions.add(key)
        else:
            violations.append(f"{rule} {module} -> {target}：{message}")

    mods = modules()
    for module in mods:
        if module not in MODULE_DUTIES:
            violations.append(
                f"R8 {module}：新模块未登记一句话职责，先答清职责与预计行数再建")
        for config, kind, target in dependencies(module):
            test_only = config.startswith("test") or config.startswith("androidTest")
            if kind == "project":
                if config == "api":
                    report("R5", module, target,
                           "禁止 api(project(...)) 透传，谁用谁显式声明")
                if target == ":app":
                    report("R4", module, target, "任何模块不许依赖 app 组装层")
                if module == ":core:domain":
                    report("R1", module, target, "domain 不依赖任何模块")
                if module.startswith(":core:") and not test_only:
                    allowed = target == ":core:domain" or (
                        module == ":core:player" and target == ":core:native")
                    if not allowed:
                        report("R2", module, target,
                               "core 只可依赖 domain（唯一例外 player->native）")
                if module.startswith(":feature:") and target.startswith(":feature:") \
                        and not test_only:
                    report("R3", module, target,
                           "feature 互不相识，跨功能走 domain 接口 + app 导航")
                if module == ":core:ui" and target in (
                        ":core:native", ":core:player", ":core:network"):
                    report("R6", module, target, "core:ui 只认识 domain 模型与 Compose")
            else:
                if module == ":core:domain" and (
                        target.startswith("libs.androidx") or target.startswith("libs.android")):
                    report("R1", module, target, "domain 零 Android 依赖")
                if "media3" in target:
                    if module == ":core:ui":
                        report("R6", module, "media3", "core:ui 不许认识播放器")
                    if module != ":core:player":
                        report("R7", module, "media3", "media3 只许出现在 core:player")
                if "quickjs" in target and module != ":core:customsource":
                    report("R7", module, "quickjs", "JS 引擎只许出现在 core:customsource")

    # R7：JNI external fun 只许在 core:native
    for base in ("app", "core", "feature"):
        for path in (ROOT / base).rglob("*.kt"):
            if "src/main" not in path.as_posix() or "build" in path.parts:
                continue
            if base == "core" and path.parts[path.parts.index("core") + 1] == "native":
                continue
            if "external fun" in path.read_text(encoding="utf-8", errors="ignore"):
                violations.append(
                    f"R7 {path.relative_to(ROOT)}：JNI external fun 只许在 core:native")

    for key in EXEMPTIONS:
        if key not in used_exemptions:
            violations.append(f"豁免已过期请删除：{key}（{EXEMPTIONS[key]}）")

    if violations:
        print("FAIL 架构依赖规则违规：")
        for item in violations:
            print("  " + item)
        return 1
    print(f"ok    架构依赖规则 R1-R8（{len(mods)} 个模块，"
          f"已知豁免 {len(used_exemptions)} 条待后续批次归位）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
