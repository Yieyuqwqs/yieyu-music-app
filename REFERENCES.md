# 参考项目与提取清单

> 这里记录"我们参考了谁、拿走了什么、还欠什么"。
> 目的：避免重复调研，也避免忘记哪块还没迁。

---


### QQ 音乐搜索接口（实测 2026-12-03，未登录）

```
POST https://u.y.qq.com/cgi-bin/musicu.fcg
{"comm":{"ct":"19","cv":"1859","uin":"0"},
 "req":{"method":"DoSearchForQQMusicDesktop","module":"music.search.SearchCgiService",
        "param":{"grp":1,"num_per_page":5,"page_num":1,"query":"周杰伦","search_type":0}}}
```

- HTTP 200，但 `req.code=2001`，`body.song.list` 为空
- 响应里带 `feedbackURL: .../common_login.html?QQAppid=100497308` → **匿名调用已被要求登录**
- 结论：**不做需要登录的 QQ 正式搜索**（平台账号登录是红线）；QQ 只接 smartbox 降级搜索，
  解析默认服务实测拒绝，暂不可播。这条写进文档，避免下一轮又去试一遍浪费 CI。
## 一、Yieyu-music-lxsp（用户自己的另一个项目，React Native + Android 原生模块）

- 本地路径（这台机器上）：`~/repo_work/Yieyu-music-lxsp-main`
- 公开改名版：`https://github.com/Yieyuqwqs/Yieyu-music`（同一套 `sound-effects` 代码）
- 语言：宿主是 Java（`SoundEffectAudioProcessor` 等），**纯 C++ 内核**在 `cpp/`

### 已迁移 ✅

| 来源文件 | 迁到我们这里 | 说明 |
| --- | --- | --- |
| `cpp/eq31.h`（560 行，C++17） | `core/native/src/main/cpp/dsp/eq31.h` | 31 段三分之一倍频程 EQ 内核，原样迁入 |
| 其 JNI 封装思路 | `dsp/eq31_abi.{h,cpp}` + `dsp/eq31_jni.cpp` + `NativeEq31.kt` | **重写**成自有 C ABI（会话式 + DirectByteBuffer 零拷贝），不复制原 JNI |
| `VisualizerTap.java` 的架构 | `cpp/audio_session.cpp` + `SoundTap.kt` | 学到关键一点：**音频线程只喂环形缓冲，FFT 在 UI 线程** |
| `SoundEffectAudioProcessor.java` 的坑 | `SpectrumAudioProcessor.kt` 第三版 | 缓冲在 onConfigure 就备好；未配置就透传；异常熔断 |
| `SoundEffectRenderersFactory.java` 的装配方式 | `audio/SpectrumRenderersFactory.kt` | 用 `setAudioProcessors(...)` 而不是整条链替换 |

### 待迁移 ⏳

| 来源文件 | 是什么 | 迁移要点 |
| --- | --- | --- |
| `cpp/vinyl.h`（613 行，C++17） | 模拟黑胶 / 胆机：偏置 tanh 造偶次谐波、xorshift 嘶声、泊松颗粒、6 点 Lagrange 分数延迟 wow、4x 过采样 | 纯 C++，可原样迁入；按 eq31 的方式配 C ABI + JNI + 仪器测试 |
| `cpp/hires_jni.cpp`（315 行） | 192k/96k/48k 升频，降级链 192→96→48→直通 | 依赖重采样内核，风险中等，放 P2 末尾 |
| `PartitionedConvolver.java`（167 行） | 分区块 FFT 卷积混响（依赖 **jTransforms**） | **Java 实现**，要**自研 C++ 版本**；可复用我们已有的 radix-2 FFT（`fft_spectrum.cpp`）。三档块大小 128/1024/8192 + 环形累加，IR 按 RMS 归一化到 -58dB |

### 混响的 IR（脉冲响应）从哪来

| 项 | 结论 |
| --- | --- |
| 资产 | 13 个 wav，共 6.5MB：`bright-hall` / `cinema-diningroom` / `feedback-spring` / `filter-telephone` / `matrix-reverb1,2` / `cardiod-35-10-spread` / `spreader50-65ms` / `s2_r4_bd` / `s3_r1_bd` / `tim-omni-35-10-magnetic` / `dining-living-true-stereo` / `living-bedroom-leveled` |
| 原始出处 | OpenAIR（CC BY 3.0，需署名） |
| 实际下载源 | **用户自己的仓库** `Yieyuqwqs/Yieyu-music`，路径 `android/sound-effects/src/main/assets/lx_sound_effects/` |
| 取法 | `sh scripts/fetch-ir.sh`：逐个 SHA-256 校验，写进 `app/src/main/assets/ir/`，**不进仓库**（`.gitignore`） |
| 取不到怎么办 | 打印降级原因 → C++ 侧回退**内置算法混响**（`reverb.h`，FDN 内核），绝不编空壳假装有 IR |
| ⚠ 踩过的坑 | 先去 `lyswhut/lx-music-mobile` 上游取，**404**——那批 IR 不在上游，只在用户仓库里 |

13 个文件的 SHA-256 已硬编码在脚本里，任何字节变化都会被发现（实测：改 1 字节 → `--check` 立刻报缺、下次运行重下）。

| `SurroundProcessor.java`（282 行） | 虚拟环绕：200Hz 分频 / M-S 加宽 / 0.6ms 头影延迟 / 2.4ms 反射 / LFO 旋转 / 能量门控 | Java，算法写得很清楚，移植到 C++ 约 300 行 |
| `HapticBass.java`（213 行） | 20–60Hz 触发手机震动 | 属 Android 层，不需要 C++ |
| `BiquadEqualizer.java` | 十段 EQ 兜底 | 我们只用 31 段，可不迁 |

### 不可用 ❌

| 来源 | 原因 |
| --- | --- |
| HRTF 头追（Steam Audio） | 参考项目里**只有头文件**，`libphonon.so` 不在仓库（CMake 明确"没有就编空壳"）。我们改为构建前下载官方 SDK + SHA-256 校验 + 条件链接（见 `scripts/fetch-steamaudio.sh`），目前只做了"链接自检"，**尚未接入渲染** |
| 参考项目的界面/主题/字体 | 那不是用户的项目，是**第三方作品**；不复制任何美术资源（背景图、字体、图标） |

---

## 二、第三方界面参考（用户提供的截图，仓库未知）

只观察**设计模式**，不复制资源：

- 设置页 = **索引 + 子页**：搜索框 + 分组小标题（彩色小字）+ 每行"图标 + 标题 + 副标题 + 右箭头"
- 全局：整张水墨背景 + 半透明玻璃卡 + 充足留白
- 播放页：旋转黑胶（圆形封面）+ 毛笔字歌词 + 逐字动效
- 主题系统：自选背景图 / 封面动态取色 / 深浅模式 / 字体字号 / 主题导入导出

→ 这些进 P4（观感），当前不做。

---

### media3 1.4.1 通知链的前置条件（已核对源码）

`MediaSessionService.onGetSession` 的 javadoc 原文：*"The service automatically maintains the returned
sessions... You don't need to manually call addSession"* ——**但它只在"有 MediaController 用本服务
SessionToken 连进来"时才会被调用**。没有人连 → 会话不进 `sessions` → `MediaNotificationManager`
不会 `addSession` → 内部控制器不存在 → `updateNotification` 永不触发 → 通知永不出现。

`MediaNotificationManager.shouldShowNotification()` 还要求：内部 controller 已连上、时间线非空、
播放状态不是 IDLE。

**结论**：只要 UI 绕开 MediaController 直接操作 ExoPlayer，就必须自己连一个 controller，
否则通知栏、锁屏控制、耳机键都不会有。

### media3 1.4.1 的"谁负责前台化"（已核对源码，别再猜）

- `MediaSessionService.onStartCommand` 处理媒体按钮；**拉起服务用 `startService`**
- 通知与前台化都在 `MediaNotificationManager.updateNotification(session, startInForegroundRequired)`：
  需要前台时它自己调 `ContextCompat.startForegroundService` + `setForegroundServiceNotification`
- 结论：**应用侧只要把服务叫起来**，不要自己再 `startForegroundService`（会和 media3 抢前台）
- 源码路径（rel 1.4.1）：`libraries/session/src/main/java/androidx/media3/session/MediaNotificationManager.java`

## 三、许可证与署名

| 组件 | 许可证 | 我们的处理 |
| --- | --- | --- |
| Steam Audio（Valve） | Apache-2.0 | `NOTICE-steamaudio.txt`，二进制构建前下载，不入库 |
| 混响 IR（13 个 wav，OpenAIR） | CC BY 3.0 | `NOTICE-ir.txt`（数据集级署名 + 未修改声明）；构建时下载不入库；规则 40 钉住"清单每个 IR 都有署名" |
| 本项目自身 | 见仓库 LICENSE（未定则发布前补） | `PRIVACY.md` 说明数据流向，`NOTICE-*.txt` 说明第三方素材 |
| eq31.h / vinyl.h / 各 Java 类 | 用户自有代码 | 迁移时在文件头注明来源 |

## 四、如果用新的 AI 会话接手

1. 读 `HANDOFF.md`（现状、坑、工具、验证方式）
2. 读 `PLAN.md`（阶段与验收）
3. 读本文件（还欠哪些模块）
4. 跑 `node scripts/selfcheck.mjs` + `node tools/audit.mjs`
5. 不要凭记忆改东西——上面三份文件 + 两个工具就是全部上下文
