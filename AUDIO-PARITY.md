# 混响 / 环绕：与老项目的差距排查（证据 + 方案）

> 用户反馈："混响还有环绕已经做出来了但没接真实数据，跟老项目一比完全没有可比性。"
> 这份文件是**排查结论**，不是实现说明。每条结论都能在代码里指到行。

## 一、先排除"没接线"

链路是通的，逐段核对过：

```
PlayerExtras 按钮 → PlayerIntent.Reverb/SurroundChanged → PlayerViewModel.process
  → MusicPlayer.setReverb/setSurround → ExoMusicPlayer → SpectrumAudioProcessor
  → SoundTap(NativeSoundTap) → yieyu_session_set_reverb/set_surround → audio_session.cpp
```

- `SpectrumAudioProcessor.onConfigure` 会把当前参数**重放**给新建的 tap（第 106~111 行），
  所以切歌/换音质导致管道重建后不会丢效果。
- `NativeSoundTap` 每个方法都是真转发，没有 TODO/空实现。
- 关闭时逐字节直通（convolver/surround 都有 `active()` 判定），这点没问题。

**结论：不是没接，是接上了但质量不达标。**

## 二、混响：五个真实缺陷

| # | 缺陷 | 证据（文件:行） | 后果 |
| --- | --- | --- | --- |
| 1 | **只接受 1/2 声道 IR**，4 声道直接拒绝 | `dsp/convolver.h` `load_ir()`：`ir_channels != 1 && ir_channels != 2 → return false` | `bright-hall.wav`（大厅，4ch）、`spreader50-65ms.wav`（卫生间，4ch）、`dining-living-true-stereo.wav` 全部装载失败 → **回退算法混响**。你以为在听大厅 IR，其实听的是 Freeverb |
| 2 | 双声道 IR 被**混成单声道**再卷积 | 同上：`0.5f * (ir[idx*2] + ir[idx*2+1])` | 没有真立体声卷积，左右同一个房间冲激 → "所有房间都是一个大厅"的糊 |
| 3 | **不做 IR 重采样** | `convolver.h` 无任何 resample；`WavReader` 也不重采样 | 音源是 48k 时，44.1k 的 IR 被当作 48k 用 → 房间小 8.8%、尾巴偏亮，越长越明显。**实测资产里 `s2_r4_bd.wav`、`s3_r1_bd.wav` 本身就是 48k**（规则 29 扫出来的） |

| 4 | 归一化目标是经验值 `0.1/rms` | `convolver.h` `scale = 0.1/rms` | 与干声比例靠猜；老项目是 `10^(-58*0.05)/rms * 44100/rate * (4ch?0.5:1)`，有参考量级 |
| 5 | **均匀分区**（块 256、FFT 1024） | `convolver.h` 头部注释明确写了"不照抄三档分区" | 早期反射被抹平、整体多 5.8ms 延迟；老项目 128/1024/8192 三档，早期反射清晰 |

对照老项目（`Yieyu-music-main/android/sound-effects/.../WaveImpulse.java` /
`PartitionedConvolver.java`）：

- `WaveImpulse` 明确接受 **1/2/4 声道**，4 声道按真立体声矩阵卷积；
- 装载时把 IR **重采样到会话采样率**（窗口加权插值）；
- `PartitionedConvolver` 三档分区，每档独立 offset；
- 归一化带采样率补偿与 4 声道减半。

### 附带发现：效果的"推不上去"

老项目卷积混响有 **原声音量 / 效果音量** 两个滑杆（截图里 80% / 240%），
我们的 `wet` 只能到 100%。这也是"怎么调都不够味"的直接原因之一。

## 三、环绕：算法逐常量一致，差在语境

逐行比过 `SurroundProcessor.java` ↔ `dsp/surround.h`：

- 常量表一致：`SPLIT_HZ 200`、`CROSS_LP 1600`、`REFLECT_LP 3000`、
  `GATE_OFF 0.004 / GATE_ON 0.090`、`ROTATE_MID_DEPTH 0.35`、`OUTPUT_TRIM 1.045`
- 模式→目标权重一致（WIDE/IMMERSE/ROTATE/VIPER 四条分支数值相同）
- 平滑系数、能量门控、增益补偿一致

**所以环绕本身不是"低配版"**。它听起来不如老项目，是两个环境差异：

1. 老项目环绕前面接着**真实卷积混响**，空间线索是"房间 + 加宽"叠加；
   我们前面是 Freeverb（缺陷 1、2、3），叠加后只剩"加宽 + 糊"。
2. 老项目能推效果音量到 240%，空间项电平本来就更高。

还有一个待验证项：**单声道素材**时 `channels < 2` 直接跳过环绕（老项目同逻辑），
所以如果某些歌的流是单声道，环绕开了也没反应——这需要真机日志确认，不猜。

## 三·五、已实施（A + B 已落地，C 待定）

`dsp/convolver.h` 重写为老项目同源的实现，逐条对应第二节的缺陷：

| 缺陷 | 现在的做法 |
| --- | --- |
| 1 只接受 1/2 声道 | 接受 **1 / 2 / 4** 声道；4 声道按 `LL, LR, RL, RR` 真立体声矩阵卷积 |
| 2 双声道混成单声道 | 左右各自 kernel，两条路径独立累加（`Path{in_ch, out_ch, ir_ch}`） |
| 3 不重采样 | 装载时按窗口 sinc（半径 24）重采样到会话率；48k 的 IR 直接可用 |
| 4 归一化偏 23 dB | 改成老项目参考：`-58 dBFS / rms × 44100/rate × (4 声道减半)` |
| 5 早期反射被抹平 | **未做**（三档分区），当下先把正确性立住，见下面 C 档 |
| 效果推不上去 | ABI 新增 `yieyu_conv_set_mix(dry, wet_gain)`；界面 wet 0~100% 映射到效果音量 **0~240%** |

配套测试（`NativeConvolverTest`，9 条）：
- `denseIrLoudness_matchesInput`：1 秒衰减噪声 IR，湿声/原声比必须落在 0.1~3；
  这条直接钉住"响 23 dB"那个历史 bug 不会回来
- `fourChannelIr_loadsAsTrueStereo`：4 声道能装载、且左右输出必须不同
- `irAtDifferentSampleRate_isResampled`：48k IR 进 44.1k 会话可用
- `identityImpulse_keepsSignal`：改成"非零且不超过原声"（旧断言的 `>inPeak/4`
  是按错误归一化写的）

规则 29 从"提示"升级为**严格失败**：以后谁再往 `assets/ir/` 放 3 声道文件、
或内核拒绝某档声道，本地 `selfcheck` 直接红，不用等真机。

## 四、还没做的一档


| 方案 | 内容 | 代码量 | 预期听感 |
| --- | --- | --- | --- |
| **A** | 修 4 声道 IR（矩阵卷积）+ IR 重采样到会话率 + 归一化改参考量级 | ~120 行 | 大厅/卫生间第一次真正用上 IR；房间之间能听出区别 |
| **B** | A + 真立体声内核（L/R 各自 kernel）+ 原声/效果双音量（效果可 >100%） | ~200 行 | 宽度和"头外感"接近老项目 |
| **C** | 三档分区（128/1024/8192）+ 计算摊到多块 | ~200 行 | 早期反射清晰度对齐；长 IR 的 CPU 也能降一个量级 |


**建议顺序：A → 装机听 → B → 装机听**。C 等 CPU 预算（我们已有 `timing()` 的 avg/max/超预算计数可判）。

不做的事：不把老项目的 Java 卷积照抄过来（`jTransforms` 依赖、且我们已有 C++ 分区实现），
只搬它解决过的**问题**：4 声道矩阵、采样率、三档分区、双音量。

## 五、这次要顺手固化的检查（防复发）

静态检查：扫 `app/src/main/assets/ir/*.ir` 的 wav 头（内容是 wav 字节，后缀 .ir 让 aapt 压缩存放），读出**声道数 / 采样率 / 位深**，
与 `dsp/convolver.h` 的接受集比对——对不上就报，不依赖编译、不依赖真机。

- 现状会命中 3 个 4 声道文件 → 先作为**提示**（不阻塞 CI），
  A 方案落地后立刻改成**严格失败**，防止以后再加一个 4 声道 IR 又静默回退。

## 六、顺带发现的更大一条：HRTF 一直是"假开着"

排查混响时仪器测试连续红，读数把话说死了：

```
hrtfDebug = 1, 0, 0, 0     # [0]可用=1  [1]渲染块数=0  [2]左右差=0
```

`yieyu_session_set_hrtf` 只把 `session->hrtf_enabled` 设成 1，
**没有调用内核的 `yieyu_hrtf_set_enabled(core, 1)`**。
内核那一层始终是"关 = 直通"，所以：界面显示已开启、`hrtfReady` 也返回 true，
但**一个渲染块都没跑过**。

这和用户当初的直觉一致："头盔那个是假数据"。不是参数不对，是开关没接。

已修：会话层开关和内核开关成对设置（关的时候也一样）。
规则 30（`core-enable-parity`）把这条固化了：会话里任何 `X_enabled = 1`
都必须能找到对应的 `yieyu_X_set_enabled(`，否则本地自检直接红。

## 七、换房间的噪声，和"IR 装载归属"

用户听出来的两个问题：**房间之间区别不明显**、**换房间有明显噪声**。三条根因：

1. **IR 装载在界面层**：`ViewModel` 读 assets 再传下去。任何一环没读到，
   整条链路就退回算法混响，而此时界面还写着房间名——这就是截图里
   "算法内核（没取到 IR）"的来源。IR 装载属于播放链路，不该由界面负责。
   现在由 `core/player/ReverbIr` 提供、`ExoMusicPlayer` 在换房间时自己读，
   界面只显示结果（`MusicPlayer.reverbIrReady`）。
2. **装载与音频线程抢数据**：旧实现在 UI 线程重建 kernel/history 向量，
   音频线程同时在读同一批向量 —— 轻则一声爆响，重则读已释放内存。
   现在 `ConvolverCore` 有"装载中"旗标：装载期间音频线程只出干声，装完恢复。
3. **湿声瞬间跳变**：装好 IR 后湿声从 0 直接到目标值就是一声"咔"。
   现在 ABI 里湿声按样本 30ms 渐变（换房间、拖推子都走这条路径）。

另外把"只换房间才重装 IR"写进播放器：拖混响量推子每帧都会发一次
`ReverbChanged`，每次都重建 256 个分区等于在音频门口砸门。

## 八、双推子（老项目的原声音量 / 效果音量）

- C ABI：`yieyu_conv_set_mix(dry, wet_gain)`、`yieyu_session_set_reverb_mix(...)`
- Kotlin：`MusicPlayer.setReverbMix(dry, wetGain)` → 界面第二个推子「原声音量」
- 混响量推子 = 效果音量：0~100% 映射到 **0~240%**（老项目那张图上的 240%）

## 九、老项目为什么"换房间真的有变化、而且不咔"（我读源码读出来的）

用户澄清过一句很关键的话：老项目（Yieyu-music，基于洛雪移动版）换房间**听得出真实变化**
而且**没有噪声**。我去读了它的切换路径，原因不是它音效做得更神，而是它**从不硬切**：

`SoundEffectAudioProcessor.processInternal()` 里：

1. 取当前房间：`currentImpulse()` 要求
   `prepared.source.equals(settings.source)` —— **用户一点新房间，这个条件立刻不成立**，
   于是返回 `null`。
2. `if (prepared != active) { active = prepared; if (active != null) active.engine.reset(); wetGain = 0; }`
   —— 此刻 `active` 变成 null，湿声目标变 0。
3. 混合循环里 `wetGain` 不是直接等于目标，而是**每样本指数平滑**：
   `wetGain += (target - wetGain) * (1 - exp(-1/(rate*0.015)))`，时间常数 15ms。
   注意这时 `wet[]` 缓冲里还是**上一块的旧湿声**，所以听起来是"旧房间淡出"，
   而不是"旧房间被掐断"。
4. 后台线程装好新 IR 后 `prepared` 换成新的、`source` 对上了，
   `active` 变成新引擎（reset 过）、`wetGain` 从 0 淡入。

**一句话：它是"淡出 →（后台装载）→ 淡入"，靠"永远不硬切"骗过耳朵。**

它这招的代价：
- 淡出期用的是上一块湿声的重复（块长 5.8ms），严格说不是真信号
- 装载期间没有任何湿声，房间之间的"空间感"是断开的

我们现在的做法（更狠）：
- 双内核 A/B，旧内核**继续真实出声**，150ms 余弦交叉淡化，
  接缝处两个房间的空间感是**叠着过渡**的（不是断开再续上）
- 关混响同理：先 30ms 把湿声淡到 0，`reverb_preset` 才置 0
  （`yieyu_conv_enabled()` 就是给这个收尾用的）
- 仪器测试钉两个不变量：切换过程**不许有台阶**、**不许掉到静音**

## 十、为什么老项目换房间"推子自己跳到正确的量"

用户给了一张对照（同一台手机、同一个界面，间隔一分钟）：

| 时间 | 选中的房间 | 原声音量 | 效果音量 |
| --- | --- | --- | --- |
| 8:51 | 教室 | 180% | 90% |
| 8:52 | 大厅 | 80% | 240% |

老项目 `src/config/soundEffectPresets.json` 里，每间房都带一对 `mainGain` / `sendGain`：

```json
{"name":"s2_r4_bd","mainGain":1.8,"sendGain":0.9,"source":"s2_r4_bd.wav"}
{"name":"bright_hall","mainGain":0.8,"sendGain":2.4,"source":"bright-hall.wav"}
```

1.8 / 0.9 正好是 180% / 90%，0.8 / 2.4 正好是 80% / 240%。
**所以不是"它自己变聪明了"，而是每张 IR 都配了校准好的干湿比，切房间时直接套上。**

为什么必须这样：同一张 IR 归一化方式相同，但"房间感"强弱差很多。
电话那种干到几乎没原声的房间（mainGain = 0），和大厅那种湿到 240% 的房间，
用同一组推子值就会一个糊一个没效果。

我们现在照搬这张表（`core/player/ReverbIr.kt` 的 `ROOMS`，13 间）：
- 换房间 → 套用该房间的 dry / wet（`ExoMusicPlayer.setReverb` 里，**在 setReverb 之后**覆盖，
  否则会被推子值重算掉）
- 界面需要显示真实生效的值 → ViewModel 把房间默认值一起写进状态，推子跟着跳
- 用户拖推子时（`needIr == false`）不碰他的调整，只有换房间才重置

两处刻意的偏差（都写在代码注释里）：
- 电话原始 `sendGain = 3.0`、室内 `2.5`，这里按内核常用上限 **2.4** 夹住
  （超过 2.4 时混响已经压过原声，听感差别小于一次误操作风险）
- 没装 IR 时 6~13 号房间不再"静音"（老实现会落到关），改用**大厅参数兜底**，
  界面仍如实标"算法内核"
