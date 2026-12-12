# 变更日志

> 手写摘要（2026-12-13 同步，依据 git log；下方自动块止于 2026-11-29，
> 待有 token 时跑 `node tools/changelog.mjs` 重新生成，手写段在自动块外不会被覆盖）：
>
> - **v0.0.0.1（2026-12-13）**：正式版版本号定版——`versionName = 0.0.0.1`
>   （`app/build.gradle.kts` 唯一定义，CI 不注入 `VERSION_NAME`）；
>   `versionCode` 与之解耦，继续由 CI 以 `github.run_number` 注入单调递增、
>   永不回退，保证覆盖更新。
> - **2026-12-12**：高级功能七项+收尾补全（`92a3216`，房间声学修正/USB DAC/DSD/
>   音乐厅 IR 库/动态范围扩展/头追/个人 HRTF）及 DSD/头追 CI 修复（至 `97c3133`）；
>   新功能大军三批共 65 项（第一批 18 `0c45b34`、第二批 18 `25f8ac5`、第三批 29 `75f6a0b`）；
>   C++ 第三波+发布就绪核心（`e15c64a`）；首页问候（五路轮换/情绪边界/推荐点播）+
>   签名 Logo 矢量描边入场动画（不可跳过）；虚拟门（JOOX provider/跨平台换源/
>   番茄分享导入）+迷你歌词行+桌面歌词穿透+锁屏通知（`32b6bc6`）。
> - **2026-12-11**：平台直连攻坚（酷狗/哔哩匿名可播、QQ 登录直连、汽水防试听）+
>   JS 自定义源沙箱+未接入设置全接（`e3b6b52`）；C++ 第一波（人声/R128/假无损/
>   波形静音裁剪 `05190e3`）、第二波（耳机校正/crossfeed/多段压缩激励/相位声码器
>   `54994d5`）；清理批删自检与冗余、字体全插件式按需下载（`475e425`）；
>   真机反馈批（抖动/歌词时钟与焦点梯度/图片导入/评论/通知重做）。
> - 更早逐轮记录见 `CHANGES.md`（历史）与 git log；功能现状见 `FEATURE-MATRIX.md`。

<!-- auto:begin -->

> 本段由 `tools/changelog.mjs` 自动生成，**不要手改**（会被下次覆盖）。
> 手写的改动说明请继续写在 `CHANGES.md`。

## 2026-11-29

**新功能**
- `tools` 零转义补丁器 tools/edit.mjs —— 治"补丁写坏还静默成功"（`5d34100`）
- `audio` 味精（黑胶/胆机）接进播放链 + 调音面板开关（`7925743`）
- `native` 味精（黑胶/胆机）迁入 —— 内核 + C ABI + JNI + 4 例仪器测试（`90dbd26`）
- `player` 31 段均衡编辑器 + 实时曲线（`5e5fd24`）
- `audio` 31 段 EQ 接到播放链，调音面板加预设（P2-①）（`c108d7a`）
- `tools` 推完自动挂后台 watcher —— 丢进去睡觉，醒了读文件（`ebb423d`）
- `tools` ship.mjs —— 改完丢进去睡觉，醒了只看一个文件（`d82232e`）
- `tools` verify.mjs 支持 --out，后台跑完把结论写进文件（`ef1eb0f`）
- `tools` 一条命令验完 —— tools/verify.mjs（`5e70ddd`）
- `dsp` EQ 开关打通到播放器（P2-① 第二步）（`bb4e606`）
- `dsp` 31 段 EQ 挂进 C 侧会话（P2-① 第一步）（`a5689dc`）
- `tools` 根因审计工具（P5）+ 按审计结果修掉两处真重复（`ebe8c38`）

**修复**
- `player` 补 Row import + 规则 19 拦住 Compose 组件漏导入（`126e97f`）
- `native` SoundTap 语法错误（`} = Unit`）+ 新增规则 18 拦住同类（`6c13b5e`）
- `tools` verify.mjs 容错刚创建 run 的 404（jobs 还没就绪）（`c301208`）
- `audio` 抽头输出 position 没推进 → 输出空缓冲 → 这就是"没声音"的真凶（`08c32fa`）
- onReset 里残留的 lastConfigureMs 引用（上一条修 SystemClock 时删了声明没删引用）（`a5338fe`）
- `audio` 音频线程不许碰 ExoPlayer —— 这就是 ERROR_CODE_FAILED_RUNTIME_CHECK 的来源（`b6c23fc`）

**性能**
- `tools` 单文件推送走 Contents API 快路（5 个请求 → 2 个）（`668094c`）
- `tools` push.mjs 改并发上传 blob + 分段计时（`5f7b664`）
- `ci` 缓存 Android SDK/NDK/CMake，砍掉每个 job 50~60 秒的重复安装（`a9fb6bd`）

**重构**
- `native` audio_session 改成 C++17 RAII，去掉手写 malloc/free（`921808f`）

**文档与工具**
- 发布策略（测试仓 → 公开版的双仓方案）（`084117d`）
- 把 design/ 三份设计文档接入交接索引（`c4d5308`）
- `plan` 把待做功能池写进 PLAN（含用户拍板的假无损鉴别器）（`eb30634`）
- `design` 加入比例系统（黄金分割怎么用、哪里不能用），覆盖旧版布局（`d4fe89c`）
- `design` UI 重建计划 —— 旧骨架作废，按设计系统重建（`2ec24fb`）
- `design` 新增视觉方向文件（大改前的定调，不动代码）（`e233161`）
- `design` 新增 UI 版式规范，抄标准不再凭感觉（`13b9a70`）
- `plan` 记录渲染升级结论与设备事实（`395870f`）
- 上下文压缩 —— 今晚的坑与新工具全部归档进 HANDOFF（`51b8e84`）
- 压缩文档结构 —— 8 个文档收敛为「必读 2 个 + 按需 4 个 + 仅追溯 2 个」（`44316a2`）
- 把"只在对话里存在"的东西全部落成文件（`cadad76`）
- 新增 HANDOFF.md —— 把上下文外化到文件，不再靠对话记忆（`e104497`）
- `plan` 重写路线表，加入 P5「收尾清理与优化」清单（`6f482b9`）

**杂项**
- 删除推送耗时探针（.verify/push-probe.md）（`16f1c8d`）
- 推送耗时探针（稍后删除）（`c88affc`）

**其他**
- 把反馈时间从 5.7 分钟压到 ~2.5 分钟（`616f131`）
- `test` fix(test) / feat(tools): 修 JVM 单测全灭，并让 CI 脚本自己挖测试报告（`15f6f45`）
- `audio` 自检行补上 playerError 的原文（`c4ab511`）

<!-- auto:end -->
