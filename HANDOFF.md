# 交接文档（CONTEXT）

> **接手只需三行**：`cat HANDOFF.md AGENT.md` → `node tools/verify.mjs local` → 看 `.verify/report.md`。
> 工作方式看 `AGENT.md`；阶段看 `PLAN.md`；**要做的事看 `PROJECT.md`**；外部参考看 `REFERENCES.md`。

> 最后更新：2026-12-12（HEAD `97c3133`，CI 全绿；平台/功能口径以 `FEATURE-MATRIX.md` 与代码为准）

## 文档地图（读什么、别读什么）

| 文档 | 什么时候读 | 行数 |
| --- | --- | --- |
| **本文件** | 每次开工必读（现状 / 坑 / 操作手册 / 文件地图） | ~300 |
| `AGENT.md` | 每次开工必读（说话方式、动手顺序、汇报格式、红线） | 111 |
| `PLAN.md` | 确定下一步做什么时 | 193 |
| `FEATURE-MATRIX.md` | 平台状态与功能清单的权威口径（与旧文案冲突时以它+代码为准） | 194 |
| `design/VISUAL-DIRECTION.md` | UI 大改的定调：现状诊断、方向选择、可执行规格、验收 |
| `design/UI-PATTERNS.md` | 版式规范：栅格/触控/字号/对比度/比例系统（所有数字有出处） |
| `design/UI-REBUILD.md` | 重建计划：旧骨架作废，按设计系统重写 |
| `REFERENCES.md` | 要迁 DSP 模块时（已迁/待迁/不可用） | 121 |
| `AUDIO-CORE.md` | **音频核心现状/不变量/参数刻度**（改音频先读这页） | 251 |
| `BUILD.md` | 需要构建细节或首轮失败定位时 | 120 |
| `README.md` | 对外说明（公开面） | 246 |
| `CHANGES.md` | **只在追溯历史时**（逐轮记录，止于早期轮次；近期以 git log + `CHANGELOG.md` 为准） | 741 |
| `.verify/report.md` | 每次推送后自动生成：CI 结论 + 失败原文 | 自动 |
| ~~`STATUS.md`~~ | **已合并进本文件**（见下） | — |


## 一、一句话现状

Android 音乐播放器（Kotlin + Compose + Media3 + C/C++ JNI，10 模块）。
8 平台客户端搜索 + 多通道解析已落地：网易云/酷我全通，酷狗/哔哩哔哩匿名直连可播，
QQ 登录后直连，汽水试听拦截+扫码登录完整版，JOOX 已接入但地区受限
（需服务区网络+账号），番茄分享链接导入+同曲匹配换源，JS 自定义源 QuickJS 沙箱
（详见 `FEATURE-MATRIX.md` §二）。
平台登录（跳转/扫码按平台而定，cookie 加密只存本机、不发网关）、
完全自定义主题为唯一模式（无预设、不跟随系统；字体插件式下载完整字库含楷体）、
首页问候+签名入场动画（不可跳过）、歌曲评论（只读）、系统 MediaStyle 媒体通知。
C++ DSP 三波、新功能三批 65 项、高级七项（房间修正/USB DAC/DSD/IR 库/
动态范围扩展/头追/个人 HRTF）均已代码落地。
**当前主线**：真机验证覆盖（登录链、歌词抖动、DLNA、USB/DSD、Auto/小部件、长跑）
与防泄漏/正式签名/测试覆盖（并行批次）；应用内自检/运行时统计链已删除，
构建门禁 `scripts/selfcheck-rs/src/main.rs` + `scripts/preflight.sh` 保留。

## 二、技术栈与模块

| 模块 | 职责 |
| --- | --- |
| `:app` | 导航、各页面（搜索/歌单/下载/设置/播放/队列/发现/在线歌单/专辑/歌手） |
| `:core:domain` | 纯 Kotlin：模型、端口接口、纯函数（零 Android 依赖） |
| `:core:mvi` | UiState / Intent / Effect / Reducer 基类 |
| `:core:network` | 8 平台搜索/直连取链/登录/评论、解析服务客户端、用户库、下载与备份落盘 |
| `:core:native` | C/C++：FFT 频谱、增益、LRC/yrc 解析、EQ31/黑胶/环绕/卷积混响/升频/HRTF（可选链接）及 DSP 三波（人声/R128/假无损/耳机校正/多段压缩/动态扩展等）音频会话 |
| `:core:player` | ExoPlayer 封装、MediaSession、直链缓存（LRU+TTL+single-flight）、USB DAC 直通/DSD |
| `:core:ui` | 完全自定义主题、流体背景、玻璃卡、歌词视图、格式化函数 |
| `:core:customsource` | 落雪式 JS 自定义源：QuickJS 沙箱 + 脚本生命周期（唯一允许 JS 引擎的模块） |
| `:feature:search` / `:feature:player` | 搜索页 / 播放页（MVI） |

## 三、阶段状态（详见 PLAN.md）

| 阶段 | 状态 |
| --- | --- |
| P0 用户库 / 在线目录 / 下载 / 逐字歌词 | ✅ |
| P1 播放链路出声 | ✅（通知链 2026-12-11 重做为系统 MediaStyle） |
| P2 DSP 接入（EQ31 → 味精 → 环绕 → 卷积混响 → 升频 → HRTF） | ✅ 代码落地，HRTF/Android Auto/小部件待真机验 |
| 平台面（8 平台 + 登录 + 评论 + JS 自定义源） | 🟡 代码落地：网易/酷我全通、酷狗/哔哩匿名直连、QQ/汽水登录直连、JOOX 地区受限、番茄分享链接+换源；登录链待真机验 |
| 观感（自定义主题唯一模式 / 字体插件下载 / 问候签名 / 歌词景深模糊） | ✅ 代码落地，真机反馈修复中 |
| 新功能三批 65 项 + 高级七项（2026-12-12） | ✅ 代码落地（淡入淡出为单播放器串行音量包络、非双混音；无缝为预解析预缓冲；USB 非硬件独占、头追测手机、HRTF stub 边界） |
| P5 根因审计工具 | 工具已落地（`tools/audit.mjs`），持续使用 |
| P6 收尾清理（删自检/统计/debug 链 + 冗余） | ✅ 清理批已执行；防泄漏/签名/覆盖率并行批次中 |
| C++ DSP 三波 | ✅ 代码落地（人声/R128/假无损/波形/耳机校正/crossfeed/多段压缩/声码器/BPM/动态扩展等） |

## 四、关键决策与理由（别重复讨论）

| 决策 | 理由 |
| --- | --- |
| 不用 Room，用户库走 DataStore + JSON | PLAN 早期结论；数据量小，避免 KSP 编译成本 |
| 抽头默认 `allowSampleModification = false` | 曾经"增益=0 把整首歌乘成静音"，频谱必须只读不改样本 |
| 音频线程不做 FFT、不碰 ExoPlayer | 跨线程访问 ExoPlayer 抛 IllegalStateException → 播放中断（1004）；FFT 同理拖慢回调 |
| 播放首曲用**真实直链**而非 `yieyu://` 伪协议 | 对齐已跑通参考实现，避免媒体类型推断问题 |
| Steam Audio 二进制不进仓库 | 单 ABI 18~21MB；改为构建前下载 + SHA-256 校验 + 条件链接 |
| 歌词解析放 C，Kotlin 只做分组 | 项目红线；且解析是纯函数，仪器测试可直接断言 |
| 不抄别人的 UI 资源 | 那套雪景是第三方项目的美术资源 |

## 五、踩过的坑（症状 → 根因 → 已加的防线）

> 注：下表中涉及应用内自检行、假无损鉴别与已删探针的行是
> 历史记录——相关代码已于 2026-12-11 清理批删除（selfcheck 规则 37 随之删除）；
> 通用防线（规则 35/39/44/47/49 等）保留，不要照历史行把探针加回来。

| 症状 | 根因 | 防线 |
| --- | --- | --- |
| 编译报 `Unresolved reference 'byteCountB'` | 字符串模板 `"$byteCountB"` 吞了标识符 | selfcheck 规则 1 |
| 一次刷出 152 条"重载歧义" | 两个文件都定义 `JsonObject.str(key)` | 规则 2 |
| 两份 `SongDto` 各自演化 | DTO 在用户库与下载里各写一份 | 规则 3 + 抽 `persistence/SongJson` |
| preflight 报括号不平衡（假警） | 测试字符串里有落单的 `{` | 规则 4（词法脱敏后才统计） |
| `detailCached` 少写 `suspend` | 非 suspend 函数里调 suspend | 规则 5（提示级：缺类型信息） |
| 17k/12k 带限样本被判"真无损"（CI #451） | 判墙基准取"1~4kHz 中位数"，稀疏谱上分母塌到 1e-30，泄漏被当成满电平 | 判墙改"相对峰值 -55dB" + 规则 37（C++/模拟器阈值必须一致） |
| 合成带限信号频谱被涂满、判不出墙 | 41 根 1800 的正弦叠加超过 Int16 上限，**自己削顶**成宽带失真 | 测试信号按 `min(1800, 12000/根数)` 分摊；probe-sim（已删） 本地 3 秒复现 |
| 17k 样本仍判"真无损"（CI #452） | 逐根 `.toInt()` 相加 = 每根一个 ≤1LSB 截断误差，41 根叠出谐波，7k 的三次谐波落在 21k | 生成器改 Double 累加+统一四舍五入；probe-sim（已删）曾增加"信号纯度 < -60dB"检查 |
| public 类暴露 internal 类型 | `DownloadManager` 构造参数是 internal 类 | 规则 6 |
| `import` 指向不存在的声明 | 包名/类名写错 | 规则 7（提示级） |
| 给 domain 加字段却忘了 UI 状态 | 忘了同步 `PlayerUiState` | 规则 13（`*Reducer.kt` 赋值式判定） |
| 新增 `.cpp` 忘了进 CMake | 文件根本没被编译 | 规则 14 |
| 头文件找不到（Steam Audio） | include 路径没加 | 规则 14（include 可解析） |
| `onDebug` 里读 ExoPlayer → 播放中断 1004 | 音频线程跨线程访问 Player | 规则 15 + 只写原子变量 |
| 升频输出峰值 6084、过零 85212（本该 ~2000） | 多相核写成 `sinc(j+frac)` 的**单边半截核**：部分相位直流增益≈0，归一化放大两万倍 | `tools/hires-check.mjs`（JS 等价实现，改完先跑它）；核改成 `sinc(j+frac-D)×窗`，sum 过小时不缩放 |
| HRTF 测试在 2048 帧上"输出全是静音" | Steam Audio Ambisonics 双耳渲染内部有上千样本延迟，2048 帧还没吐出来 | 测试至少喂 8192 帧 |
| HRTF 测试断言"左右必须不同"却失败 | 输入左右同相：**居中的声音在双耳渲染下本来就该左右相同**（没有方位信息） | 测双耳线索必须用非对称素材（只响左声道），并额外断言右耳更轻（头影） |
| 卷积湿声恒为 0，探针显示"收到 0.366 但输入频域 0" | **测试信号左右完全反相**（±12000 逐样本交替），单声道下混正好为 0 | 规则 23（测试里逐样本交替直接判失败） |
| 加了新探针却永远读到 0 | convDebug 三处长度没同步（Kotlin `IntArray` / C ABI `int values[]` / JNI `jint values[]`），少改一处不报错、只静默读 0 | 规则 25（三处长度必须一致） |
| 用 `grep "a\|b"` 查不到东西，误判"代码没写进去" | **Android toybox 的 grep 不支持 `\|` 交替**，静默返回 0 结果 | 规则 24（scripts/*.sh 里出现即失败）；交互式命令一律用 `-E` |
| 抽头关闭时能播、打开后没声音 | 抽头写回路径依赖宿主 ByteBuffer 字节序 / 增益被写成 0 | 抽头改"C 侧只读分析"、增益独立开关 |
| 8 个单测全灭 | `onFlush()` 里调 `android.os.SystemClock`，纯 JVM 单测里 android.* 是 not mocked | selfcheck 规则 16（native main 禁 import android.*） |
| 三 job 连坐编译失败 | 删了 `lastConfigureMs` 字段忘删 `onReset()` 里的赋值 | —— （这类只能靠编译，CI 已够快） |
| **有进度没声音（真凶）** | 抽头用 JNI 直接写内存，不推进 ByteBuffer position → `flip()` 后 limit=0 → 输出空缓冲 | JVM 单测用"假抽头也照 JNI 只写内存"锁住；处理器里显式 `output.position(offset+len)` |
| 自己把命令杀了 | `pkill -f "tools/verify.mjs"` 连当前 shell 的命令行一起匹配 | 不用 pkill 做进程清理 |
| 环绕"开了没效果" | `kWide` 分支把侧声道加宽后**没写回 l/r**，结果被丢掉 | `NativeSurroundTest.wideMode_changesStereoImage` |
| 混响"推满没反应" | 参数平滑算成局部变量、**没回写成员**，平滑值恒为初值 | 同上 + `wetUp_producesAudibleTail`（停止输入后必须有余响） |
| CMake 报找不到源文件 | 本地有、**漏提交**（reverb 三个文件） | selfcheck 规则 23（CMake 列出的源文件必须存在） |
| `Unresolved reference 'context'`（CI #403） | 给无参函数 `StringBuilder.collect()` 里加了需要 context 的逻辑 | 加逻辑前先看函数签名缺什么参数；报错行号指向的是"用"的位置，不是"没有"的位置 |
| `'val' cannot be reassigned`（CI #402） | 新增 `val calls` 与函数原有的调试计数器 `calls` 撞名，两处 `calls++` 变成给 val 赋值 | 规则 21（同函数内 val 被 ++/-- 判红） |
| preflight 误判 MediaStore（CI #403） | 规则用 `MediaStore` 裸词匹配，把"为什么不走 MediaStore"这句注释也算了进去 | 只匹配 import / `MediaStore.` / `MediaScannerConnection`，并排除 `.verify/` |
| 补丁脚本自己语法错 | 中文引号/`${}` 撞外层模板字符串，补丁没打上还误以为改完了 | 改文件用"片段文件 + 纯字符串拼接"，少用内嵌模板 |
| CI 报 `ReverbIr.kt:43:1 Unclosed comment`（行号跟问题无关） | KDoc 里把 `ir/*.wav` 当通配符写——**Kotlin 块注释会嵌套**，注释里的星号加斜杠又开一层，把后面的代码整段吃掉 | selfcheck 规则 31（词法扫描嵌套/未闭合注释）；注释里描述路径，不写通配符 |
| 换混响房间"咔"一声 | 新 IR 装进同一个内核 + `wet_now` 直接归零 → 旧房间尾巴从满音量被硬切 | 双内核 A/B 150ms 余弦交叉淡化（`conv_abi.cpp`）；仪器测试 `roomSwitch_crossfadesInsteadOfCutting` 钉"台阶"与"空洞" |
| 换房间"推子不跳、听感不对" | 每张 IR 需要**自己的**干湿校准（老项目 mainGain/sendGain），用一组推子会一个糊一个没效果 | 房间表 `ReverbIr.ROOMS` 自带 dry/wet；规则 32 钉住"房间表 ↔ fetch-ir 清单"一一对应 |
| 关混响"咔"一声 | `reverb_preset` 直接置 0 → 卷积不再被调用，湿声瞬间消失 | 先 30ms 淡出，`yieyu_conv_enabled()` 返回 0 才置 0；`turningReverbOff_fadesInsteadOfCutting` |
| 换房间音量先掉一下 | `set_enabled(1)` 每次都把 `wet_now` 归零再淡入（loadIr 会顺手调它） | 只有"从关到开"才归零 |
| 交叉淡化后声音发脏 | 原地处理下 `in` 已被旧内核写成湿声，新内核又卷了一遍 | 新内核喂 `dry_source` 干声副本 |
| CI 报一串 `Unresolved reference 'Report'/'label'/'verdict'`（#449） | androidTest 里写了 `NativeLosslessProbe.Report`，实际类型是顶层 `LosslessReport`——**类型名写错会连带所有成员一起 unresolved**，看着像一堆错其实只有一个错 | selfcheck 规则 35（只查 `:`/`is`/`as`/`->` 后的类型位置，常量比较不误报；注入故障已验证会响）；报错出现"同一变量所有成员都 unresolved"时先怀疑类型名 |
| native job 报 `could not connect to TCP port 5554: Connection refused`（#450） | 宿主 KVM 抖动，模拟器压根没起来——**不是代码错**，却最容易让人去改一堆本来对的代码 | workflow 加 `emulator-boot-timeout` + 第一次 `continue-on-error` + `-wipe-data` 重试一次；`tools/ci.mjs` 打印"判定：环境抖动"；selfcheck 规则 36 钉住这套配置不能被删 |
| 仪器测试报"Process crashed"、假无损在界面永远是 `-`（CI #454） | `YIEYU_LOSSLESS_SLOTS` 被定义两次（ABI 头 = 8，`audio_engine.h` = 6）。JNI 按 6 开栈数组、内核按 8 回填 → 越界写坏栈；且返回值 6 ≠ Kotlin 的 8，`pollLossless()` 恒为 null。编译全绿，只有仪器测试炸 | 槽位数只在 `dsp/lossless_probe_abi.h` 定义一次；`fill_slots(out, capacity)` 带容量；JNI 要求"写入数 == 槽位数"；三处 `static_assert` 对齐；selfcheck 规则 39 拦"同名宏两值"（注入故障已验证会响，同值/守卫/LOG_TAG 不误报） |
| 本地 selfcheck 全绿、CI 报 `macro-duplicate`（#456） | 两条错：①扫描把**构建时下载**的 Steam Audio 头（`cpp/include/phonon*.h`，被 gitignore，本地根本没有）当自家代码；②把 `#if/#else` 分支里的互斥定义（`IPLAPI` 的 dllexport/visibility、`IPL_NUM_BANDS` 11/3）当成"两个值" | 扫描排除第三方与生成物（`*/include/phonon*.h`、`third_party/`、`node_modules/`）；规则 39 改成只把**带 `#else/#elif` 的条件块**算互斥（按深度一刀切会让 include 守卫把规则弄哑——这个坑修的时候当场又踩了一次，已加自测钉住） |
| 歌在放、通知栏里什么都没有、自检行 `ntf=0 nerr=-` | 通知**渠道**被用户关成了"无"（安卓 12+ 可以长按通知彻底关掉某个渠道）。已存在渠道的 importance **程序改不回来**，`createNotificationChannel` 对它是空操作，且没有任何报错 | `ChannelGuard.ensure()` 发现 `IMPORTANCE_NONE` 就删掉重建一次（尊重用户，只自愈一次）；自检行加 `ch=`(渠道档位) `perm=`(应用级开关) `rch=`(自愈次数)；规则 47 禁止绕过 ChannelGuard 直接建渠道 |
| 规则写了、自测也过了，但**主流程根本没调用**（规则 44/45/46 中招） | 规则函数加进 selftest 不等于会跑：`run()` 里没有那一行，它永远不参与判定，PASS 依旧是 PASS——"假的安全性" | 元测试「每条规则都接进了主流程」：`export function check*` 必须在 `run()`（或 `tools/audit.mjs`）里出现，否则自测直接失败 |
| 自绘通知编译报 `Unresolved reference 'PlaybackProbe'`（#462） | 新文件在 `service` 包，黑匣子在 `core.player` 根包，漏 import | 本地没有编译器，静态规则查不出；靠习惯：新文件先写 import 区，见五之二 |
| 自绘通知编译报 `buildMediaButtonPendingIntent` 未解析（#462） | 用了 media3 库内部 API（看着像公开的） | 改自己模块的显式广播 `NotificationActionReceiver`；规则 46 拦库内部符号（注释里出现也算） |
| 仪器测试编译报"不实现抽象成员 `createCustomAction`"（#466） | 照着印象实现 `MediaNotification.ActionFactory`，实际 1.4.1 有**四个**抽象成员（两大自定义动作 + 建 PendingIntent） | 实现第三方接口前先拉对应版本源码核对（这次是 raws.githubusercontent 上 `androidx/media/1.4.1` 的 `MediaNotification.java`），不靠记忆 |
| | 编译报 `onConnect` / `onDisconnect` overrides nothing（#478 #479） | ①会话回调属于 `MediaSession.Callback`，不在 `MediaSessionService` 上；②media3 的方法名是 **`onDisconnected`**（不是 `onDisconnect`），连/断线还有 `onPostConnect` | 写 media3 回调前先确认「回调属于哪个类 + 方法名逐字对」；规则 53 已在提交前拦这两类错（含少个 d 的拼写） |
| 仪器测试报"`onNotificationChanged` overrides nothing" + "不实现抽象成员"（同一处） | `Provider.Callback` 的参数是 `MediaNotification`，不是 `Notification`；参数写错时编译器只会说"没实现"，指向性很差 | 看到"不实现抽象成员 + overrides nothing"成对出现，先怀疑**参数类型**写错，而不是方法名 |
| 仪器测试断言"点通知主体必须能回到 App"失败（#467） | 测试跑在**库模块**（`com.yieyu.core.player`）里，没有可启动的 Activity，provider 走 `getLaunchIntentForPackage` 自然拿到 null | 用例里显式 `MediaSession.setSessionActivity(...)`——真机上这个值本来就由 PlaybackService 设置，这样验的是"provider 有没有用上它"，而不是系统会不会启动 App |
| 歌在放、自检行正常，但通知栏里没有媒体通知（真机截图） | 三种"看起来一样"的原因分不清：构建通知抛异常 / 服务没起来 / 通知被划掉或被系统吞。以前只能靠截图猜，而截图里"没有"不携带任何信息 | `NotificationProbe`：自检行加 `ntf=`（系统是否真持有 id=1001）`nerr=`（构建异常名）`nago=`；provider 构建失败降级成最小通知；`startService` 失败也记进 `nerr` |
| 歌在放、频谱在跳、自检行全绿，**通知栏却完全空**（真机截图，`ntf=0 nerr=-`） | **修正过的结论**：启动调用是有的，但只在 `play()` 那条路径里（`startService` 失败还被 runCatching 吞了）；`resume()/next()/previous()/playAt()` 都不启动服务。而 MediaSession、通知、锁屏、耳机键都挂在 `MediaSessionService` 上，服务不活它们不存在，编译器也不会报 | 播放入口全部收进 `startPlayback()` → 先 `serviceStarter.ensureStarted()` 再推状态；自检行加 `svc=RUNNING/STOPPED(原因)`，**下一次截图就能指认断点**；规则 49 结构检查（声明了 MediaSessionService 就必须有人拉起）；规则 50 抓"删 import 仍在用类字面量"（本轮真的这么红的） |
| 服务活着（`svc=RUNNING`）、渠道建了（`ch=low`），通知仍不出现（`ntf=0 nago=-`），真机截图 | **media3 的会话只有在有 `MediaController` 连进来时才被服务接管**（`MediaSessionService.onGetSession` javadoc 明写"service automatically maintains the returned sessions"——但前提是有人连）。我们 UI 直接操作 Hilt 单例 ExoPlayer，从不连 controller → 会话不被接管 → 内部通知控制器不存在 → `createNotification` 一次都不会被调用 | 服务里自建一个 `MediaController`（`SessionToken` + 自身组件名，异步 build，`onDestroy` 释放）；自检行加 `ctl=`（会话连着的 controller 数，0 = 通知链没开启） |

## 五之二、本地查不出、只能等 CI 的错（分类 + 自查口诀）

**为什么单列一节**：这台机器没有 Kotlin/C++ 编译器（见第六节）。所以"本地全绿"只证明
「静态规则没命中」，**不等于「能编过」**。把这类错单独列清楚，出红时就不用瞎猜。

| 类别 | 典型报错 | 本地能不能查出 | 自查口诀 |
| --- | --- | --- | --- |
| 漏 import / 包名错 | `Unresolved reference 'PlaybackProbe'`（#462） | ❌ 不能 | 新建文件第一件事：把用到的类按包名核对一遍，同模块不同包也要 import |
| 用了库内部 API | `Unresolved reference 'buildMediaButtonPendingIntent'`（#462） | ❌ 不能 | 看到 `MediaButtonReceiver`/`internal`/`@RestrictTo` 就当不存在；规则 46 已拦 |
| 类型名写错 | 同一个变量的所有成员一起 `Unresolved`（#449） | ❌ 不能 | **一串同变量报错 = 只有一个错**，先怀疑类型名，别逐个改成员 |
| 资源 id 拼错 | 编译过、真机通知栏崩/消失 | ❌ 不能 | 规则 45 拦"自绘引用的 id 必须在布局里" |
| 宏/常量两处定义 | 编译过、仪器测试崩（#454） | ⚠️ 半能 | 规则 39；常量只留一处定义 |
| 模拟器没起来 | `could not connect to TCP port 5554`（#450） | ❌ 不能 | 这是环境抖动，**别改代码**；规则 36 + `ci.mjs` 会判"环境抖动" |
| 仪器测试断言失败 | `Process crashed` / 断言不符 | ❌ 不能 | 仪器测试本地跑不了，只能看 CI；涉及 JNI 的一律按"数据契约"先写单测 |

**出红时的正确顺序**：`node tools/ci.mjs failed` → 只看它抽出的错误行 → 判"真错/环境抖动" →
真错就一次修完同类（例如 #462 的两条都是"引用了不存在的东西"），不要一条一条推。

**写新代码时的三条硬习惯**（都是从红过的记录里换来的）：
1. 新文件先写 import 区，再写实现——反过来最容易漏
2. 调用库 API 前先问"这是公开 API 还是库内部实现"，拿不准就用 Android 自带能力
3. 涉及资源（布局/图标/字符串）的，同时加静态规则钉住 id 与资源是否存在
## 六、工具（长期资产，不要删）

| 工具 | 用途 | 用法 |
| --- | --- | --- |
| `scripts/preflight.sh` | 结构/红线不变量 + 静态自检 + 根因审计（后两者需 node） | `sh scripts/preflight.sh` |
| `tools/begin.mjs` | 开工报到：远端 HEAD + 文档漂移 + 清单证据 + 最近 CI，写 `.verify/begin.json` 当推送凭据 |
| `tools/gate.mjs` | 推送闸门：无凭据 / 过期(>12h) / HEAD 变了 / 清单 LIE / 文档漂移没一起推 → 拒绝（自带 7 条自测） |
| `tools/status.mjs` | 清单 ✅ 的证据核对：测试数/文件存在/符号存在；勾了但无证据 = STATUS LIE（preflight 会失败），有证据没勾 = STALE 提醒 |
| `scripts/selfcheck-rs/src/main.rs` | 静态规则集（条数以 `--selftest` 输出为准，别在文档里写死数字） | `sh scripts/selfcheck.sh` |
| `PROBES.md` | 诊断探针的保留/开关化/改名决定（P6 执行依据） |
| `tools/audit.mjs` | 根因审计：重复定义 / 特判堆积 / 字符串补丁 / 待办 | `node tools/audit.mjs [--strict]` |
| `tools/ci.mjs` | 等 CI、报结论、抓编译错误原文 | `node tools/ci.mjs watch` |
| `scripts/fetch-steamaudio.sh` | 取 Steam Audio（校验 SHA-256，失败则编 stub） | `sh scripts/fetch-steamaudio.sh` |
| `scripts/fetch-ir.sh` | 取混响 IR 13 个（校验 SHA-256，取不到则回退内置混响） | `sh scripts/fetch-ir.sh [--check]` |
| `tools/edit.mjs` | 零转义补丁器：改文件不再写 node -e，锚点不唯一就一个字节不动 | `node tools/edit.mjs 补丁.md [--dry]` |
| `tools/changelog.mjs` | 从提交历史生成 CHANGELOG.md（自动块，勿手改） | `node tools/changelog.mjs --limit 80` |
| `tools/ship.mjs` | 提交 + 等闸门 + 写报告，一条命令 | `node tools/ship.mjs --msg 说明.md 文件…` |
| `tools/verify.mjs` | 本地静态检查 + 等 CI + 解析失败用例 | `node tools/verify.mjs [local\|ci\|all] [--out 文件]` |
| `tools/table-fix.mjs` | 修被劈开的 Markdown 表格（续行接回 / 删中间空行） | `node tools/table-fix.mjs --write` |
| `tools/conv-check.mjs` | 卷积算法验证：JS 重实现分区卷积，与朴素卷积逐点对比（无编译器也能验） | `node tools/conv-check.mjs` |
| `tools/hires-check.mjs` | 升频算法验证：JS 重实现多相 sinc，数 1kHz 过零率（发现过"半截核"那种致命错） | `node tools/hires-check.mjs` |





**规矩**：每修一个 bug，往 `scripts/selfcheck-rs/src/main.rs` 加一条规则或用例；能扩现有规则就不新增。

## 六之二、出事怎么取证

应用内黑匣子/自检报告（`PlaybackProbe`、`NotificationProbe`、`OnDeviceReport`、
播放页自检行）已于 2026-12-11 清理批删除，不再靠界面自检行取证。
出事顺序：CI 报告（`tools/ci.mjs`）→ 静态门禁（`scripts/selfcheck-rs/src/main.rs`、
`scripts/preflight.sh`）→ 真机复现描述（哪一步、什么症状）→ 代码级定位。
`core` 下新增 `*Probe.kt` 仍受规则 44 约束：记了必须有人读。

## 七、怎么验证（没有本地编译器）

| 目的 | 手段 |
| --- | --- |
| 编译是否通过 | 推 GitHub，CI 的 `apk` job |
| 单测是否通过 | CI 的 `test` job（项数以 CI 报告为准，不在此写死） |
| C/C++ 是否真的能跑 | CI 的 `native` job（x86_64 模拟器跑仪器测试） |
| 真机行为 | 用户真机复现 + 截图/描述（应用内自检行已删）；本地无 Profiler，性能结论以真机为准 |

本地验证以静态门禁 + CI 为准；真机行为（抖动、歌词对齐、通知、登录链）
只能由用户在真机上确认，代码级优化不要冒充真机结论。

## 八、当前未解决

1. 平台边界（非工程问题，不绕过）：JOOX 地区限制（大陆出口恒空，需服务区网络+账号）；
   番茄无 Web 面+设备风控（只有分享链接导入+同曲匹配）；QQ 匿名直连被拒（需登录）；
   汽水匿名试听拦截（完整版需扫码登录）；付费内容依赖用户自己账号权益。
2. 真机待验：转场垂直抖动、歌词滚动延迟/对齐与焦点梯度、设置/播放页对齐、
   图片导入、评论与通知、平台登录链（QQ ptlogin/酷狗扫码签名/汽水 QR/WebView cookie 提取）、
   Android Auto/桌面小部件、DLNA 设备兼容、USB DAC/DSD/DoP、房间修正测量、
   各 ROM 锁屏样式、长跑稳定性；真模糊需 API 31+。
3. HRTF/Steam Audio：.so 不进仓库，缺失编 stub 并如实报不可用；个人 HRTF 为参数化近似；
   头追测手机姿态；USB 直通非硬件独占；DSD 默认转 PCM、DoP 有条件（见 README 已知限制）。
4. 防泄漏加固 + 正式签名 + 测试覆盖提升：并行批次进行中，结论以该批次交付为准，
   本文不预写。一起听歌/代理中继等服务器条件（deferred）。

## 九、下一步（按顺序）

1. 真机验证批：登录链逐平台、抖动/歌词/设置对齐/图片导入/评论/通知、长跑三场景
2. 防泄漏/签名/覆盖率批次合流后，更新 `RELEASE.md` 与本文对应段落
3. 真机问题按根因修（不层叠 if 补丁）；功能冻结后再走发布清单（`PROJECT.md` §3）

## 十、文件地图（改东西先看这里）

| 想改什么 | 去哪 |
| --- | --- |
| 搜索/平台/歌词/评论接口 | `core/network/.../source/`（各平台 Provider、`CommentProvider.kt`、登录相关） |
| 直链解析（网关） | `core/network/.../source/ResolveClient.kt`；平台直连在各 Provider；JS 自定义源在 `core/customsource/` |
| 用户库（收藏/歌单/最近播放） | `core/network/.../library/` |
| 下载 | `core/network/.../download/` |
| 播放器与音频链 | `core/player/.../ExoMusicPlayer.kt`、`audio/SpectrumRenderersFactory.kt` |
| 抽头与 DSP（C 侧） | `core/native/src/main/cpp/audio_session.cpp`、`dsp/` |
| 歌词解析（C） | `core/native/src/main/cpp/lrc_parser.c` |
| 界面骨架/主题 | `core/ui/`（自定义主题/对比度）、`app/.../AppearanceSettings.kt`、`FontSettings.kt`；问候/签名在 `app/.../HomeGreeting.kt` 等 |
| 高级七项 | 房间修正/IR 库 `core/domain/.../util/RoomCorrection.kt`、`IrLibrary.kt`；头追/个人 HRTF `core/domain/.../model/HeadTracking.kt`、`PersonalHrtf.kt`；USB/DSD `core/player/.../audio/BitPerfect.kt`、`Dsd*.kt`；动态扩展 `core/native/.../dsp/expander*` |

## 十一、操作手册（这台机器上怎么干活）

**环境限制（先看这条，能省很多时间）**

本地**没有 Android 编译链**（无 JDK/NDK/Gradle 环境时）：

- 不能本地编译、不能本地跑仪器测试 → **编译/单测/仪器测试验证走 CI**；
  本地只跑静态门禁（`scripts/preflight.sh`、`scripts/selfcheck-rs/src/main.rs`、`tools/audit.mjs`）
- 提交方式以当轮环境为准（有 git 用 git，没有时用 `tools/push.mjs` 走 GitHub Git Data API）
- 拿不到 logcat / adb 时，真机靠用户复现描述+截图定位（应用内自检行已删除）

**常用命令**

| 目的 | 命令 |
| --- | --- |
| 提交（一次多文件） | `node tools/push.mjs "说明" 文件1 文件2 …` |
| 等 CI 并抓错误 | `node tools/ci.mjs watch 900` |
| 只看最近一次 CI | `node tools/ci.mjs` |
| 静态自检（规则条数以 `--selftest` 输出为准，每条带自测 + 元测试"规则必须接进主流程"） | `sh scripts/selfcheck.sh`（`--selftest` 只跑规则自测） |
| 根因审计 | `node tools/audit.mjs`（`--strict` 才失败） |
| 结构/红线检查 | `sh scripts/preflight.sh`（会顺带跑上面两个） |
| 取 Steam Audio SDK | `sh scripts/fetch-steamaudio.sh`（失败则编 stub） |

**Token**：放 `~/.ghtoken`（内容只有 token 本身），或设 `GH_TOKEN` 环境变量。脚本不会打印它。

**硬性禁忌**

- 不要把网络返回的内容直接管道给解释器执行（系统会直接拒绝，属于安全拦截）。
  需要执行时先 `curl -o 文件` 落盘，再单独运行。
- 不要往仓库塞大二进制（Steam Audio 每个 ABI 18~21MB，走 fetch 脚本）
- 改完必须小步提交，提交说明写"为什么"，不是"改了什么"
- 每修一个 bug：往 `scripts/selfcheck-rs/src/main.rs` 加规则或用例（规矩写在脚本头部）
- 写文档时注意：文档里出现危险命令样式也会被静态防护拦下，描述行为而不是抄命令

**每次收工前**

1. `HANDOFF.md` 更新现状/坑表（这轮新踩的坑必须进表）
2. 阶段有变化就更新 `PLAN.md`
3. 迁移了新的参考模块就更新 `REFERENCES.md`

## 十二、历史交接单归档

原来的 `STATUS.md`（201 行，记录了第 1~13 轮的交接内容）已合并到这里/`CHANGES.md`：

- 每轮做了什么、CI 红绿原因 → 全在 `CHANGES.md`（逐轮，含 run 号）
- 当前状态 → 本文件 §一 / §三
- 待办与顺序 → 本文件 §九 + `PLAN.md`

**保留 STATUS.md 毫无意义**：它每次都被追加，越写越长，而真正要看的只有上面三处。
所以删掉，避免"两份状态互相打脸"。
