# 音频核心（现状 · 不变量 · 坑）

> 这份文档回答三件事：**这条链现在到底做了什么、哪些是真的、什么条件下会崩**。
> 接手的人先读这页，再读 `AUDIO-PARITY.md`（和老项目逐项对比的推理过程）。
> 最后更新：2026-11-30

## 一、信号链（顺序就是代码顺序）

`core/native/src/main/cpp/audio_session.cpp` 的 `yieyu_process_block()`：

| 顺序 | 阶段 | 实现位置 | 关掉时 |
| --- | --- | --- | --- |
| 0 | 主增益（C 侧） | `yieyu_apply_gain` / `_soft` | 硬限幅或软削波各一条路径 |
| 1.4 | 味精（黑胶/胆机） | `dsp/vinyl_*`（C++） | 逐字节直通 |
| 1.5 | 31 段均衡器 | `dsp/eq31_*`（C++） | 逐字节直通 |
| 1.55 | 混响 | 有 IR → `dsp/conv_*`；无 IR → `dsp/reverb.h` 算法 | 完全不调用 |
| 1.6 | 环绕 | `dsp/surround_*` | 逐字节直通 |
| 1.7 | 头追双耳（HRTF） | `dsp/hrtf_*` | 逐字节直通 |
| — | 升频（Hi-Res） | `dsp/hires_*`，由 Kotlin 侧单独接在输出率切换处 | 关 |

为什么是这个顺序：**先把音色塑造完（味精→EQ），再做空间（混响→环绕→双耳）**。
顺序反了，EQ 会把混响尾巴一起削，听起来"又湿又闷"。

## 二、"哪些是真的"对照表

| 模块 | 现状 | 证据/防线 |
| --- | --- | --- |
| 混响（卷积） | **真**：分区块 FFT 卷积，13 张真实 IR | 仪器测试 `wavParsesAndLoads` / `identityImpulse_keepsSignal` / `denseIrLoudness_matchesInput` |
| 混响（算法兜底） | **真**：Schroeder 型；没装 IR 时用大厅参数兜底 | `reverb.h` + 界面如实显示"算法内核" |
| 换房间 | **真无缝**：双内核 A/B，150ms 余弦交叉 | `roomSwitch_crossfadesInsteadOfCutting`（台阶 + 空洞两个不变量） |
| 关混响 | **淡出 30ms 再关** | `turningReverbOff_fadesInsteadOfCutting` |
| 31 段 EQ | **真**：31 个 peaking biquad 级联 | `NativeEq31Test` |
| EQ 预设曲线 | **9 组是"十段插值"的旧数据，待换自研 31 段** | 见第八节待办 |
| 味精（黑胶/胆机） | **真**：软削波 + 噪声 + 6 点 Lagrange 抖晃 + 4× 过采样 | `NativeVinylTest` |
| 环绕 | **真**：三种模式各有算法（声场/沉浸/旋转） | `NativeSurroundTest` |
| 头追双耳 | **真**（Steam Audio 链接成功时）；失败则**开关不可用且如实标注** | `NativeHrtfTest`；绝不"假装打开" |
| 升频 | **真**：多相 Blackman sinc 重采样 | `NativeHiresTest` |
| 频谱抽头 | **真**：只读抽取，不改样本 | `SpectrumAudioProcessorTest`（"抽头不许改样本"是硬契约） |

## 三、混响的 13 间房与校准量

数据在 `core/player/src/main/java/com/yieyu/core/player/ReverbIr.kt` 的 `ROOMS`，
来源是老项目 `src/config/soundEffectPresets.json` 的 `mainGain` / `sendGain`。

| preset | 房间 | IR | 原声(dry) | 效果(wet) |
| --- | --- | --- | --- | --- |
| 1 | 电话 | filter-telephone.wav | 0.0 | 2.4（原始 3.0，夹住） |
| 2 | 教堂 | s2_r4_bd.wav | 1.8 | 0.9 |
| 3 | 大厅 | bright-hall.wav | 0.8 | 2.4 |
| 4 | 电影院 | cinema-diningroom.wav | 0.6 | 2.3 |
| 5 | 餐厅 | dining-living-true-stereo.wav | 0.6 | 1.8 |
| 6 | 卫生间 | living-bedroom-leveled.wav | 0.6 | 2.1 |
| 7 | 室内 | spreader50-65ms.wav | 1.0 | 2.4（原始 2.5，夹住） |
| 8 | 立体声 | s3_r1_bd.wav | 1.8 | 0.8 |
| 9 | 矩阵混响① | matrix-reverb1.wav | 1.5 | 0.9 |
| 10 | 矩阵混响② | matrix-reverb2.wav | 1.3 | 1.0 |
| 11 | 心形扩散 | cardiod-35-10-spread.wav | 1.8 | 0.6 |
| 12 | 磁性立体声 | tim-omni-35-10-magnetic.wav | 1.0 | 0.2 |
| 13 | 反馈弹簧 | feedback-spring.wav | 1.8 | 0.8 |

规则：
- **换房间就套用这间房的 dry/wet**（`ExoMusicPlayer.setReverb`，必须在 `setReverb` 之后覆盖），
  界面推子跟着跳——这就是老项目"点完推子自己变到正确量"的行为。
- 用户拖推子时不重置（只有 `needIr` 为真才套用）。
- IR 不进仓库：`scripts/fetch-ir.sh` 下载 + 逐个 SHA-256 校验 + CI 缓存。

## 四、不变量（改代码前先确认不会破坏它们）

1. **抽头只读**：频谱抽取不得修改任何样本（`SpectrumAudioProcessorTest`）。
2. **切换不许有台阶**：换房间/关混响时相邻样本差 ≤ 稳态基线 × 3 + 2000。
3. **切换不许有空洞**：切换窗口内不许出现整段静音。
4. **未就绪即直通**：任何 DSP 未就绪/关闭时必须逐字节 `memcpy`，不许"半成品处理"。
5. **音频线程不做重活**：IR 装载、kernel 重建都在调用线程；音频线程只出干声或旧内核的声音。
6. **不许假装有效果**：Steam Audio 失败、IR 缺失时必须如实降级并在界面写明。

## 五、参数与刻度（别自己发明第二套）

| 界面 | 内部 | 说明 |
| --- | --- | --- |
| 效果音量 0~240% | `wet_gain` 0~3.0 | 100% ≈ 2.4；老项目刻度 |
| 原声音量 0~200% | `dry_gain` 0~2.0 | 老项目最高 1.8 |
| 主增益 0~200% | C 侧 `apply_gain` | 硬限幅/软削波两条路径 |
| 混响量推子 | `reverbWet` 0~1 | 归一化用，显示时 ×240 |

## 六、怎么验证（没有本地编译器时）

```sh
node scripts/selfcheck.mjs          # 33 条静态规则，每条带自测
sh scripts/preflight.sh             # 自检 + 根因审计 + 结构检查
node tools/verify.mjs local         # 本地整链
node tools/ci.mjs failed            # CI 红了，直接抓失败原文
```

真机自检行：播放页底部那行 `音频自检：...`，含
`tap=`（抽头）、`st=`/`playing=`（播放器状态）、`err=`（错误码）。

## 七、已知的坑（每条都有防线，别再踩）

完整表在 `HANDOFF.md` 第五节（34 行）。和音频直接相关的：

| 症状 | 根因 | 防线 |
| --- | --- | --- |
| 有进度没声音 | 抽头把样本乘成 0 / Kotlin 侧契约错 | `SpectrumAudioProcessorTest` + 抽头只读契约 |
| 换房间"咔" | 新 IR 装进同一内核 + `wet_now` 归零 → 旧尾巴被硬切 | 双内核交叉淡化 + 台阶/空洞不变量 |
| 关混响"咔" | `reverb_preset` 直接置 0 → 卷积不再被调用 | 30ms 淡出 + `yieyu_conv_enabled()` 收尾 |
| 换房间音量掉一下 | `set_enabled(1)` 每次都把湿声归零 | 只有"从关到开"才归零 |
| 交叉淡化后声音变脏 | 喂给新内核的是**湿声**（原地处理，in 已是 out） | 喂干声副本 `dry_source` |
| 点房间没声音 | 房间表/下载清单/资产三处对不上 | 规则 32 一一对应校验 + `ReverbIrTest` |
| 只支持 5 间房 | `preset.coerceIn(0, 5)`、`dry≤1.5`、`wet≤2.4` 三处夹死 | 上限统一放宽到 13 / 2.0 / 3.0 |
| 6~13 号没 IR 时静音 | 算法内核 `preset > kMax` 落到关 | 用大厅参数兜底 |

## 八、假无损鉴别器（内核已完成，接线待 UI 阶段）

| 项 | 位置 | 说明 |
| --- | --- | --- |
| 内核 | `dsp/lossless_probe.h` | 逐帧功率谱累加 → 找高频墙 → 档位 + 置信度 |
| ABI | `dsp/lossless_probe_abi.h/.cpp` | `feed` 允许音频线程（只下混入队），`drain/report` 只在分析线程 |
| JNI | `dsp/lossless_probe_jni.cpp` | direct buffer 零拷贝；另给 ShortArray 离线路径 |
| Kotlin | `NativeLosslessProbe.kt` | `Report.label` 永远带"大概率"；帧数不够就说"还判不了" |
| 测试 | `NativeLosslessProbeTest`（5 例） | 满频段/16k 墙/12k 墙/样本不足/重置 |

**判墙算法（2026-12-01 重写，CI #451 之后）**：

1. 每 bin 取 **3 bin 平均**，压掉单根正弦的窗泄漏尖峰；
2. 0dB 基准 = **全曲峰值**（不再用"1~4kHz 中位数"当分母）；
3. 从 20kHz 往下扫，第一个"比峰值高不过 **-55dB** 衰减"的 bin 就是截止点；
4. 置信度 = 数据量（10 秒满） × 墙以上残留干净程度。

为什么废掉"1~4kHz 中位数"：它假设这一段一定有内容。遇到稀疏谱（正弦梳、
单音、电音长音）时这段基本都是空 bin，中位数塌到 1e-30，
于是任何窗泄漏都被算成满电平的"强内容"，截止点被顶到扫描上限——
17k 截断的样本被判成"真无损"。换成相对峰值后不再依赖这个假设。

**本地等价验证**：`node tools/probe-sim.mjs`（约 3 秒，preflight 里会跑）。
同一套窗/FFT/阈值/分档，四种典型频谱直接看截止点：

| 合成信号 | 本地实测截止 | 判档 |
| --- | --- | --- |
| 满频段 20k | 19832Hz | 真无损 |
| 17k 截断 | 17044Hz | 320k |
| 14.8k 截断 | 14643Hz | 中档 |
| 11.5k 截断 | 11456Hz | 低档 |

**合成信号必须按根数分摊幅度**：41 根 1800 的正弦加起来能到 7 万，
超过 Int16 的 32767 就削顶；削顶是宽带失真，频谱被涂到奈奎斯特，
于是"17k 截断"被自己的削顶判成"真无损"——CI #451 三条仪器测试全红的真正原因。
仪器测试里的合成器已按 `min(1800, 12000/根数)` 分摊。

**还有一层：合成信号不能自己带脏（#452）**

即使不削顶，**逐根 `(sin * amp).toInt()` 再相加**也是错的：每根都带一个
≤1LSB 的截断误差，41 根叠起来就是几十 LSB 的谐波失真——7kHz 的三次谐波
正好落在 21kHz，扫描上界因此"有内容"，17k 的墙被判没。

| 生成方式 | 墙以上残留（17k 样本实测） | 结果 |
| --- | --- | --- |
| 逐根截断再相加 | **-55.7dB**（正好压着 -55dB 阈值） | 判成真无损 ❌ |
| Double 累加、最后四舍五入一次 | -72.8dB | 判 320k ✅ |

所以 `tools/probe-sim.mjs` 除了验算法，还验**信号纯度**：
墙以上 600Hz 起的最高 bin 相对全曲峰值必须 < -60dB。
这条检查在 preflight 里跑，两类"信号自己带脏"的老毛病都会当场露馅。

**阈值漂移防线**：`selfcheck` 规则 37 要求 `-55.0 / 8000.0 / 21000.0 / 19500.0 / 16000.0 / 14500.0`
这六个常量在 C++ 与模拟器里同时存在；只改一边会当场报错。

**判定口径（写死在这，别在界面里另发明一套）**：

| 截止频率 | 档位 |
| --- | --- |
| ≥ 19.5kHz | 大概率真无损 |
| 16 ~ 19.5kHz | 约 320k 转码 |
| 14.5 ~ 16kHz | 约 192~256k |
| < 14.5kHz | 128k 或更低 |

**接线（已完成 2026-12-01）**：

- 会话常驻一个鉴别器（`audio_session.cpp`），音频线程只 `feed` 原始输入（处理前，自己加的 EQ 不能把结论带偏）
- UI 线程每秒 `pollLossless()`：内部先 `drain(16)` 补做 FFT，再取结论；FFT 永远不在音频线程
- 切歌（`onMediaItemTransition`）自动 `resetLossless()`，否则上一首的频谱会算到下一首头上
- 播放自检行尾巴多一段 `ll=17.0k/1.00/2`：`截止/置信度/档位`；攒不够 10 秒时显示 `?Ns`
- 接线测试 `NativeSessionLosslessTest` 2 例：走真实 `process_block` 路径 + reset 归零

**还没做**：播放页的完整面板（F1 排版在 `PLAN.md`，术语收折叠区）。
现在是"自检行能看到、界面还没呈现"——别把它当成"功能已完工"，但也不是空壳。

## 九、还没做（按用户定的顺序）

1. ✅ **自研 9 组 31 段曲线**（2026-11-30 完成）
   - 唯一真相：`core/native/src/main/cpp/dsp/eq31_presets.h`，9 组各 31 个显式 dB 值
     （平坦/低音/人声/高音/摇滚/流行/古典/电子/柔和）
   - 取表通道：`yieyu_eq31_preset_gains` → JNI 挂在 `NativeAudioBridge.nativeEqPresetGains`，不必建会话
   - Kotlin 侧 `EqPreset` 只留 id + 中文名，**不再按频率插值**；取不到表返回 null，界面如实说"不可用"
   - 防线：自检规则 34（每组 31 值 / ±12dB / 9 组 / Kotlin 禁止自算）+ 仪器测试 `NativeEqPresetTest`（5 例）
   - 踩坑：审计工具把新数据表当"独立内核"要求 ABI/CMake/测试 → 已在 `tools/audit.mjs` 登记"附属表"
     （SUBORDINATE），而不是造一个假 ABI 文件
2. ✅ **预设保存/自定义**（2026-12-01 完成）
   - 域层：`EqCurve` + `EqCurves`（校验/清洗，纯函数）+ `EqPresetCodec`（0x1F/0x1E 纯文本，不引序列化库）
   - 存储：`EqPresetStoreImpl`（SharedPreferences 单 key、整表原子写、同名覆盖、读盘绝不抛）
   - 界面：调音面板内置 9 组下面多一排——用户曲线芯片（点击应用）+「存当前曲线」+ 删除二次确认
   - 约定：应用用户曲线走同一个 `setEq(enabled, gains)`，不另开通路；删曲线不改当前声音
   - 防线：`EqPresetCodecTest` 11 例（段数/夹取/NaN/名字清洗/坏记录跳过/版本不认就丢）
3. 真机长跑（切歌/后台/蓝牙切换下的会话重建计数）
4. UI 大改（`design/` 下的三份规范是准绳，不是现在的界面）
