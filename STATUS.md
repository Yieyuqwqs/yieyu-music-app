# 项目状态（交接单）

> 生成时间：2026-11-28 · 更新：2026-11-29（P0 编译风险审计 + CI 重做）

## 修复：App 内放不出声（2026-11-29，真机已确认出声）
原因：播放器与坤音有两处差异——① MediaItem 用 `yieyu://` 伪协议而非真实直链；
② 换掉 AudioSink 插了频谱抽头。两处都能导致"进度在走、没有声音"。
改法：首曲用解析好的真实直链（同坤音）；`AUDIO_TAP_ENABLED = false` 回到系统默认音频管线。
- CI #351 三 job 全绿；真机确认出声
- 频谱条因此变空（有意关闭）；抽头已重写（不猜字节序），待启用验证
- 新增播放诊断：`playback-log.txt` 写在用户选的 SAF 下载目录

## P2-② 逐字歌词（2026-11-29，已完成并 CI 验证）
C 侧新增 `yieyu_parse_yrc`（跳 JSON 元信息行、按字块铺平），JNI + Kotlin 桥接，
网络改走 `/api/song/lyric/v1&yv=-1`，播放页当前行按字上色。降级链：逐字 > 行级 > Kotlin 兜底。
- CI #347 三 job 全绿（native job 在模拟器上跑了 3 个逐字仪器测试）
- CI #348 三 job 全绿（网络 + 界面）
- 未做：逐字翻译/音译（接口返回空）、迷你歌词窗仍是行级、真机未验

## P2-① 离线下载（2026-11-29，已完成并 CI 验证）
SAF 目录选择 + 单线程顺序下载 + HTTP Range 断点续传 + 暂停/继续/移除。
入口：在线歌单页、专辑页、自建歌单页的「下载全部」，下载页替换了原占位页。
- CI **run #345 三 job 全绿**；新增 `DownloadRulesTest` 10 项；单测合计 **86 项**
- 未做：写标签/封面/歌词、下载后的本地曲库分类
- 未验证：断点续传与 SAF 权限持久化只能真机验

## P1 在线目录（2026-11-29，已完成并 CI 验证）
发现页（推荐歌单 + 65 个榜单）、在线歌单（分页 + 播放全部 + 整单存进我的歌单）、
专辑页、歌手页（热门歌曲 + 专辑网格）。搜索在客户端不变，全部只读公开接口。
- 歌单全量走 `trackIds` + `/api/song/detail` 分批 50 首（`track/all` 要登录，404）
- CI **run #342 三 job 全绿**；新增 `CatalogParsingTest` 10 项；单测合计 **76 项**
- 已知限制：歌曲没有 artistId，点歌进不了歌手页；真机仍未装机点过

## P0 用户库（2026-11-29，已完成并 CI 验证）
收藏 / 最近播放 / 自建歌单改为单一数据源（`LibrarySnapshot`），DataStore + JSON 落盘，
不再各自存一份。歌单页拆三块 + 新增歌单详情页。收藏改用同一份存储但接口签名不变。
- CI **run #339 三 job 全绿**；新增 `LibraryCodecTest` 16 项；单测合计 65 项
- 产物：release 6.2MB / debug 24.8MB
- 未验证：**真机未装机点过**（详见 CHANGES.md 第 13 轮）

## 一句话
代码与自动化检查已就绪，**唯一缺口是一次真实构建**——本机（Android 手机）无 JDK/SDK/NDK，无法执行。

## P0 本轮已完成（2026-11-29）
目标：让 CI 第一次 run 就能出包，并且失败时一次看全所有错误。

| # | 改动 | 为什么 |
|---|---|---|
| 1 | `NetworkModule` 去掉 `@Provides RemoteApiService`，改由 `RemoteApiFactory` 每次调用新取实例 | 原来是 `@Singleton`，**设置页改 baseUrl 后不生效**（Retrofit 只按第一次配置创建），接 BFF 时必踩 |
| 2 | 新增 `RemoteApiFactory` 端口 + `@Binds RemoteApiProvider` | 让上面的改动可测（单测注入假 API），不联网 |
| 3 | 显式声明 `compose-foundation` / `compose-animation`（core:ui、feature:*、app） | 代码直接调 `Canvas`/`LazyColumn`/`AnimatedVisibility`，之前靠 material3 传递依赖，升级即炸 |
| 4 | app 显式声明 `lifecycle-viewmodel-ktx` | `SettingsViewModel` 用 `viewModelScope`，之前靠传递依赖 |
| 5 | CI 重写成 `apk` + `test` 两个并行 job，共用 `.github/actions/setup` | 出包不被单测连坐；失败各有日志；`--continue` 一次收集所有模块错误 |
| 6 | CI **不再注入 API Key**（只注入 baseUrl） | `buildConfigField` 会把 key 编进 APK，反编译即可拿走 |
| 7 | Media3 1.4.1 的 API 签名逐个核对（真实 sources jar） | 消除 `DefaultAudioProcessorChain`/`buildAudioSink`/`queueInput` 的不确定性 |

已核对结论（可直接依赖）：
- `DefaultAudioSink.Builder.setAudioProcessorChain(AudioProcessorChain)` 存在，`DefaultAudioProcessorChain(vararg AudioProcessor)` 内部**会自动补** `SonicAudioProcessor` + `SilenceSkippingAudioProcessor` → 你现在的倍速能力不会丢
- `DefaultRenderersFactory.buildAudioSink(Context, Boolean, Boolean)` 签名一致，`SpectrumRenderersFactory` 覆写正确
- `BaseAudioProcessor.getOutput()` 会**把 buffer 交出去**并置空；`replaceOutputBuffer` + `position/flip` 的用法正确
- Material3 1.3.0：`Surface(onClick=)`、`LinearProgressIndicator(progress={})`、`TextFieldDefaults.colors(focusedContainerColor=)`、`AssistChip` 均稳定可用

## 第 4 轮：直连 LX-Source 网关（2026-11-29）

老项目（Yieyu-music-lxsp）的「API + key」层实测有坑，已按真实网关（本机按 1101 端口跑的 LX-Source 1.1.17）
重写了一版客户端，并顺手做了「测试连接」。

| 改动 | 文件 |
| --- | --- |
| 新增网关协议层（地址归一 / 音质词汇 / 降档链 / 占位音频判定） | `core/network/.../lxs/LxProtocol.kt` |
| 新增网关客户端（源清单/搜索/取流/歌词/封面/verifyKey） | `core/network/.../lxs/LxSourceClient.kt` |
| 新增适配层（→ 工程内 `MusicApiService`） | `core/network/.../lxs/LxSourceMusicApiService.kt` |
| 删除 BFF 客户端（Retrofit 那套） | `core/network/.../remote/*` |
| 设置项默认值：地址 `http://127.0.0.1:1101`、头 `X-Request-Key`、**不再要求尾斜杠** | `RemoteApiSettingsImpl.kt`、`core/network/build.gradle.kts` |
| 设置页新增「测试连接」（先验地址、再验密钥）+ 提示 4 秒自动消失 | `SettingsViewModel.kt`、`SettingsScreen.kt` |
| 删除自建 BFF（`server/`） | 网关已承担该层 |

## 第 6 轮：纠正分工（搜索在客户端）

用户实测反馈：设置页填 `https://c.wwwweb.top` + key 后，搜索报「接口不存在」——
因为那台是 **IKUN 解析服务**（只有 `POST /app/getUrl`），没有 `/api/v1/search`。

于是按「**API 和 key 只负责解析音乐，搜索全在客户端**」重排：

| 改动 | 文件 |
| --- | --- |
| 客户端搜索/歌词/封面/联想（网易云公开接口，纯函数可单测） | `source/NeteaseApi.kt`（新） |
| 解析客户端：IKUN `/app/getUrl` 与 LX-Source `/api/v0/url` **自动识别** | `source/ResolveClient.kt`（新） |
| 装配层：搜索走客户端、直链走解析服务 | `source/MusicApiServiceImpl.kt`（新） |
| 协议常量（地址归一/音质词汇/降档链/占位音频） | `source/SourceProtocol.kt`（新） |
| 删除上一版 `lxs/`（LX-Source-only 实现） | `core/network/lxs/`（删） |
| 平台能力：`MusicPlatform.searchable`（只有网易云为 true） | `core/domain/.../MusicSourceSettings.kt` |
| 平台列表：无搜索源的平台灰掉 + 「搜索未接入（仅解析）」 | `feature/search/.../PlatformSelector.kt` |
| 设置页文案 + 「测试连接」分别验解析服务与客户端搜索 | `SettingsScreen.kt` / `SettingsViewModel.kt` |

## 第 8 轮：把 C/C++ 真正接上

| 改动 | 文件 | 为什么 |
| --- | --- | --- |
| FFT 改 `thread_local` 复用缓冲 + 2 的幂校验 | `cpp/fft_spectrum.cpp` | 原来每次调用 malloc（音频线程），且非 2 的幂会算错 |
| JNI 桥的全局缓冲改 `thread_local` | `cpp/native_bridge.cpp` | 音频线程与 UI 线程并发会互相踩 |
| 新增软限幅 `yieyu_apply_gain_soft` | `cpp/pcm_utils.c` + `audio_engine.h` | gain>1 时硬钳位会把波形削成方波，听感刺耳 |
| LRC 支持 `[offset:±ms]` | `cpp/lrc_parser.c` | 网易云歌词常见偏移标签，以前被忽略 |
| 译文合并（C 解析 + 领域对齐） | `Models.kt`(`Lyric.withTranslation`)、`NeteaseApi`、`MusicRepositoryImpl` | 以前只用了 `lrc`，`tlyric` 白拿 |
| 歌词页显示译文 | `ImmersiveLyrics.kt`、`LyricWindow.kt`、`PlayerScreen.kt` | 接上之后要看得见 |
| 设置页显示引擎状态 | `NativeSelfCheck.kt`（改成可读状态）、`SettingsScreen/ViewModel` | 「接上了」要有可见证据 |
| 14 个 JNI 仪器测试 | `androidTest/NativeAudioBridgeTest.kt`（7 → 14） | 新增 offset / 软限幅 / 确定性 / 并发 |
| CI 新增 `native` job（x86_64 模拟器） | `.github/workflows/android.yml` | 以前 JNI 测试只在文档里，从没真的跑过 |

## 第 10 轮：P2 播放链路 + 热更新 + R8 + 清理

| 改动 | 文件 | 说明 |
| --- | --- | --- |
| 直链缓存：LRU(64) + TTL + single-flight | `core/player/.../playback/UrlResolver.kt`（新） | TTL 取解析服务的 `_cacheTTL`/`expi`，**硬性不超过 5 分钟** |
| DataSource 不再联网 | `ExoMusicPlayer.kt` | 未命中抛 `UrlNotReadyException`，异步补齐再 `prepare()`；去掉 `runBlocking` |
| 失败自愈 | `ExoMusicPlayer.kt` | 清缓存 → 逐档降音质（只影响这一首）→ 跳过（单曲循环不跳） |
| 预取下两首 | `ExoMusicPlayer.kt` + `UrlResolver.prefetch` | 切歌少一次网络往返 |
| 频谱脱离 MVI | `PlayerContract/Reducer/ViewModel/Screen` | 20fps 的频谱以前塞在 UiState 里 → 整页 20fps 重组；现在只有 `SpectrumBars` 订阅 |
| 热更新（配置级） | `core/network/config/RemoteConfigRepository.kt`（新）+ `remote/config.json`（新） | 改仓库里的 json 就能换解析服务地址/关搜索/发公告，不用发版 |
| R8 打开 | `app/build.gradle.kts` + `proguard-rules.pro` | release: minify + shrinkResources；规则覆盖 `@Serializable`/JNI/枚举 |
| CI 每次都编 release | `.github/workflows/android.yml` | R8 漏 keep 通常运行时才炸，必须每次都跑 |
| 死代码清理 | `Glass.kt`(supportsBlur)、`PlayerExtras.kt`(ExtraRow)、24 条未使用 import | 见「注意」 |

**注意（差点自己踩坑）**：清理未使用 import 时把 `getValue`/`setValue` 也删了 ——
`by remember` 这类委托在正文里根本不出现这两个名字。已恢复 9 个文件，并给推送前预检加了第 6 条规则
（`by` 委托必须有 `getValue`/`setValue` 导入）。

## CI 历史（每一次红都在教一件事）

| run | commit | 结果 | 原因 / 修复 |
| --- | --- | --- | --- |
| #298 及更早 | 11-28 的旧代码 | ✅ | 基线本来就是绿的（`STATUS.md` 早先写的「从未编译过」是过期信息） |
| #299 | `815b487` | ❌ | `PlatformSelector.kt:46 Unresolved reference 'positionInParent'` —— Compose 1.7 已删该 API → 改用 `localPositionOf` |
| #300 | `b33877e` | ✅ | 127s/131s 绿，49 项单测 |
| #301 | `364c319` | ❌ | `ResolveClient.kt:107/:162 Unresolved reference 'downgradeLadder'` —— 写成了 **object 内的成员扩展**，只有该 object 作用域可见 |
| #302 | `fd465b94` | ✅ | 164s/93s 绿，**58 项单测**（新增 `SourceMapperTest` 9 项） |
| #303 | `c57c95b` | ❌ | apk ✅，但 `test` / `native` 各挂在一个**写错的测试期望**上（不是功能 bug）：`LyricTranslationTest` 的 EMPTY 断言、软限幅用 30k×2 必然饱和 |
| #305 | `fffe9e0` | ❌ | `progressTicker()` 漏了 `suspend`（重写播放器时手误） |
| #306 | `10abe90` | ❌ | 编译过了，但 `PlayerReducerTest` 还在引用已删除的 `SpectrumUpdated`/`spectrum` |
| #307 | `fcd6057` | ❌ | R8 规则语法错：`<1>();` 不是合法构造器写法 → 改成 `INSTANCE`/`serializer()` 规则 |
| #308 | `e9b8497` | ✅ | **三 job 全绿**：apk 203s（含 R8 release）· test 98s · native 369s；**release APK 6.3MB**、mapping.txt 43MB |
| #304 | `b2fb029` | ✅ | **三个 job 全绿**：apk 116s · test 96s · **native 180s（模拟器 14 个 JNI 测试，0 失败）** |

> 教训：**Kotlin 的成员扩展属性/函数只在声明作用域可见**。文件级才跨文件可用。
> 现在推送前预检会专门扫「成员扩展」并告警（`scripts/` 之外的临时脚本，已写进 CHANGES）。

## 已验证（自动化，可复现）
```bash
sh scripts/preflight.sh     # 14 项，全绿
sh scripts/check_impl.sh    # 4 项接口实现完整性，全绿
```
| # | 检查 | 结果 |
|---|---|---|
| 1 | version catalog 引用完整（41 accessor） | ok |
| 2 | 包名 / 目录一致（42 文件） | ok |
| 3 | 大括号平衡（kt/c/cpp/h） | ok |
| 4 | JNI 符号双向匹配（4 个） | ok |
| 5 | settings 与模块目录一致（8 模块） | ok |
| 6 | 红线：无 MediaStore 调用 | ok |
| 7 | 红线：无 JS 引擎 | ok |
| 8 | 红线：无 LiveData | ok |
| 9 | 红线：ExoPlayer 仅 `:core:player` | ok |
| 10 | Manifest 组件类存在 | ok |
| 11 | MusicPlayer 实现完整（13 成员） | ok |
| 12 | Reducer 实现完整（3 个） | ok |
| 13 | ViewModel 均声明 reducer（3 个） | ok |
| 14 | AudioProcessor 实现完整（1 个） | ok |

## 未验证（必须靠构建）
- Kotlin 编译、Hilt/KSP 代码生成
- C/C++ 编译（NDK + CMake）
- Media3 1.4.1 若干 `@UnstableApi` 签名（`DefaultAudioSink.DefaultAudioProcessorChain` 风险最高，备用写法见 BUILD.md）
- 运行时行为：播放、通知栏切歌、频谱、seek

## 代码地图
| 模块 | 职责 | 关键文件 |
|---|---|---|
| `:app` | 路由、MiniPlayer 挂载、通知权限、native 自检 | `MainActivity.kt` `NativeSelfCheck.kt` |
| `:core:domain` | 纯 Kotlin 模型/仓储接口/UseCase | `Models.kt` `MusicUseCases.kt` |
| `:core:mvi` | UiState/Intent/Effect/Reducer/MviViewModel | `MviViewModel.kt` |
| `:core:network` | **客户端搜索（网易云公开接口）+ 解析服务（IKUN / LX-Source 自动识别）** | `source/NeteaseApi.kt` `source/ResolveClient.kt` `source/MusicApiServiceImpl.kt` `source/SourceProtocol.kt` |
| `:core:native` | **C + C++ + JNI**：FFT 频谱、增益、抽头接线 | `fft_spectrum.cpp` `pcm_utils.c` `native_bridge.cpp` `NativeAudioBridge.kt` `SpectrumAudioProcessor.kt` |
| `:core:player` | ExoPlayer 封装、MediaSessionService、懒解析 URL | `ExoMusicPlayer.kt` `service/PlaybackService.kt` `audio/SpectrumRenderersFactory.kt` |
| `:feature:search` | 搜索页（MVI） | `SearchScreen.kt` |
| `:feature:player` | 播放页 + MiniPlayer + 频谱柱 | `PlayerScreen.kt` `SpectrumBar` `MiniPlayer.kt` |

## 解锁下一步只需一条命令
```bash
gradle wrapper --gradle-version 8.11.1
./gradlew :app:assembleDebug --stacktrace
```
或直接推 GitHub：`apk` 与 `test` 两个 job 并行跑，APK / 测试报告都会上传到 Actions 页面。

## 拿到第一份日志后的执行顺序
1. 按 `BUILD.md` 的「首轮失败定位」表修编译错误（一次看全，不必逐个试）
2. 出包成功 → 装机 → 确认「能启动、能搜索（会报错是正常的，因为还没有 BFF）」
3. P1：写 BFF（`/search /url /lyric /suggest`，契约见 README 与 PLAN.md）→ App 能出声
4. P2：播放链路「预解析 + LRU + 降级 + 跳过」，去掉 DataSource 里的 `runBlocking`，进度/频谱拆流
5. P3：`Song` 加 `source` 字段（只加字段，不引入端口抽象）
6. P4：SimpleCache 流式缓存 → 逐字歌词 → 单曲下载
（想接第二个音源时，才做 PLAN.md 里 P5 的端口 + registry）
