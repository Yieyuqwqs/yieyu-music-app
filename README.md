# YieYu Music

`com.yieyu.musicplayer` · Android 原生音乐播放器 · 作者：夜雨

Kotlin + Jetpack Compose + Media3 + Hilt + C/C++ JNI。
多模块单人单间，依赖单向，播放链路串行首链即播。

## 核心

- **播放**：Media3 / ExoPlayer，队列即 playlist，锁屏 / 通知 / 蓝牙原生控制；解析串行逐个试，拿到能播的直链立刻播，不竞速、不套预算、不设否决层。
- **来源**：网易云、QQ、酷狗、酷我、哔哩哔哩、汽水、JOOX、番茄八平台搜索与取链；自有 Rust 解析服务、LX 网关、落雪式 JS 自定义源（QuickJS 沙箱，只能发受限网络请求）。
- **账号**：扫码 / 网页登录，登录后自动同步个人歌单；评论可发、可点赞（哔哩哔哩可带图，网易云带图与酷我发评论未接，界面如实标注）；QQ「我在听歌」状态同步。
- **一起听歌**：双人平等控制，任一方可暂停 / 切歌 / 加歌，共享队列与进度。
- **歌词**：逐行 / 逐字 / 译文 / 罗马音，聚焦渐变滚动，校准工具，桌面歌词，迷你播放器歌词行。
- **音效**：C/C++ DSP 引擎——31 段 EQ、卷积混响（13 间 IR，APK 内压缩）、环绕、黑胶、频谱 FFT、增益与软限幅；音频抽头异常自动熔断退化为直传。
- **外观**：唯一完全自定义主题，无预设、不跟随系统；自定义背景、字体插件式完整下载、玻璃大圆角。
- **更新**：软件内检查、下载、SHA256 校验、签名比对后安装；更新清单由自有服务器自动同步。

## 架构

| 模块 | 职责 |
| --- | --- |
| `:app` | 组装与路由，不堆业务 |
| `:core:domain` | 纯 Kotlin 模型、端口、用例，零 Android 依赖 |
| `:core:network` | 平台搜索 / 取链 / 登录 / 评论 / 解析客户端 |
| `:core:player` | ExoPlayer 封装、媒体会话、串行解析链 |
| `:core:native` | C/C++ DSP、FFT、歌词解析、JNI |
| `:core:ui` | 主题、背景、歌词视图等共享 UI |
| `:core:customsource` | JS 自定义源沙箱，唯一允许 JS 引擎的模块 |
| `:feature:*` | search / player / settings / library / discovery / tools / together，一屋一事 |

依赖方向：`feature → core → domain`，构建期架构检查拖红违规。
生产 Kotlin `if` 322、正则 0，守卫上限只降不升。

## 构建

| 项 | 版本 |
| --- | --- |
| Gradle | 8.14 |
| Android Gradle Plugin | 8.13.2 |
| Kotlin / KSP | 2.3.21 / 2.3.16 |
| Compose BOM | 2026.06.01 |
| Hilt | 2.58 |
| compileSdk / minSdk | 36 / 24 |
| JDK | 17 |

```bash
gradle wrapper --gradle-version 8.14
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
./gradlew test
sh scripts/preflight.sh
python3 scripts/test_logic.py
```

CI 顺序：守卫（先查 `if`，再查架构）→ 审计 → 测试 → 打包。
release 开 R8 与资源压缩，正式签名 fail-closed，缺签名密钥直接红，不用 debug 指纹兜底。
形式化验证（TLA+ / Kani / CBMC）只在云端正式版门禁运行，不进 APK。

## 边界

- 个人项目，不上架分发；付费内容只走用户自己的账号权益，不绕过付费、地区与风控。
- JOOX 受地区限制；番茄无直连，靠分享链接导入与跨平台同曲匹配。
- 平台 cookie 加密存本机，只注入对应平台域名，不进备份、不发给解析网关。
- 本应用无卡密 / 授权系统；解析网关卡密框只是解析字段。
- CI 全绿不等于真机修好，播放结论以真机出声为准。

## 文档

- 构建细节：`BUILD.md`
- 功能与限制全表：`FEATURE-MATRIX.md`
- 发布与签名：`RELEASE.md`

— 夜雨
