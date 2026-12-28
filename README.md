# YieYu Music（com.yieyu.musicplayer）

在线音乐播放器：Kotlin + Compose + Media3 + Retrofit + Hilt + Coil + **C/C++ JNI**，
MVI 单向数据流 + Clean Architecture 多模块。

> 个人学习项目：只解析公开网页接口，不内置平台（网易/QQ 等）账号密钥，
> 不绕过付费/版权；勿上架分发。内置的自有解析服务共享令牌是公开标识、
> 不是鉴权凭据（打进 APK 的密钥总能被提取），服务端按客人档限流封顶，
> 主人权限走一人一钥匙，见 `docs/security-token-retirement.md`。

> **当前状态（2026-12-13，以代码与 `FEATURE-MATRIX.md` 为准）**
> - 正式版版本号 **v0.0.0.1**（`versionName = 0.0.0.1`，定义在
>   `app/build.gradle.kts`；`versionCode` 由 CI 以 run_number 单调递增、
>   与 versionName 解耦，覆盖更新靠它判定）。
> - 8 平台客户端搜索 + 多通道解析：网易云/酷我全通（网关解析可播）；酷狗/哔哩哔哩
>   匿名客户端直连可播；QQ 需登录后直连（匿名直连被服务端拒绝）；汽水匿名只有
>   30–60 秒试听（时长校验拦截，不拿试听冒充全曲）、扫码登录后直连完整版；
>   JOOX 已接入但受地区限制（服务端按 IP 判版权，需服务区网络+服务区账号）；
>   番茄无 Web 面、无直连，仅支持分享链接导入单曲元数据 + 跨平台同曲匹配换源播放。
>   解析通道三条：客户端直连官方接口 / IKUN·LX-Source 网关（用户自配）/
>   JS 自定义源（落雪式脚本，QuickJS 沙箱）。详见下方平台表。
> - 平台账号登录已接（设置→平台账号，跳转/扫码按平台而定，cookie 加密只存本机、
>   只注入对应平台域名，绝不发给解析网关）；登录解锁 QQ 全量搜索与直连、汽水完整版、
>   网易云/QQ/酷狗/酷我/哔哩个人歌单同步。登录链仍待真机逐平台验证。
> - 完全自定义主题是**唯一**主题模式（自选背景图/视频壁纸/取色/字体字号行距，
>   无预设主题、不跟随系统）；字体插件式按需下载完整字库（含楷体，不打包进 APK、
>   不做子集化）；首页五路轮换问候 + 签名 SVG 路径描边入场动画（不可跳过）。
> - 功能面：C++ DSP 三波、2026-12-12 新功能三批共 65 项、高级七项（房间声学修正/
>   USB DAC 直通/DSD 播放/音乐厅 IR 库/动态范围扩展/头追空间音频/个人 HRTF）
>   均已代码落地，清单与已知限制见下文及 `FEATURE-MATRIX.md`；真机验证覆盖仍在补。
> - 应用内自检/运行时统计链已删除，构建门禁 `scripts/selfcheck-rs/src/main.rs` +
>   `scripts/preflight.sh` 保留。设置页两个字段：BASE_URL（**不用填结尾斜杠**）
>   + API_KEY；旁边有「测试连接」。

## 红线自查
| 红线 | 落地方式 |
| --- | --- |
| 本地音乐只走用户授权（禁 MediaStore） | 无 MediaStore 扫描、无媒体读取权限；本地音乐经 SAF 目录扫描导入或从文件管理器打开音频文件，目录由用户主动授权 |
| JS 引擎只进沙箱 | QuickJS 仅限 `ALLOW_QUICKJS` 标注的沙箱宿主文件（落雪式自定义源，脚本只能发受限网络请求，不碰文件/账号 cookie/反射）；Rhino 禁；WebView 只用于内嵌平台官方登录页（拿 cookie，`ALLOW_LOGIN_WEBVIEW` 标注文件）；歌词由 **C 代码**解析，频谱由 **C++ FFT** 计算 |
| 不参考落雪音乐 | 结构、命名、接口契约原创 |
| 不用老旧 MVVM | 无 LiveData；单一 UiState + Intent + 纯函数 Reducer |
| UI 不碰 ExoPlayer | ExoPlayer 仅存在于 `:core:player`，`internal` 只给 MediaSessionService |

## 模块
| 模块 | 职责 |
| --- | --- |
| `:app` | 路由（发现/搜索/歌单/专辑/歌手/下载/播放/队列/设置/外观/平台账号/桌面歌词等）、导航、通知权限、桌面小部件、问候/签名 |
| `:core:domain` | 纯 Kotlin：Model、Repository/端口、UseCase、`PlaybackCodec`、高级功能纯逻辑（头追/个人 HRTF/房间修正/IR 库等） |
| `:core:mvi` | `UiState` / `MviIntent` / `MviEffect` / `Reducer` / `MviViewModel` |
| `:core:network` | **8 平台客户端搜索 + 平台直连取链 + 平台登录 + 评论 + 解析服务（`source/ResolveClient`）**、收藏/历史/歌单/下载/备份/来源配置 |
| `:core:native` | **C**（增益、LRC/yrc 解析）+ **C++**（FFT 频谱、31 段 EQ、黑胶/环绕/卷积混响/升频、人声掩蔽/R128/多段压缩/动态范围扩展等 DSP 三波、HRTF 可选链接、JNI）+ 音频抽头 |
| `:core:player` | ExoPlayer 封装、MediaSessionService、懒解析 URL、USB DAC 直通/DSD 解码、DataStore 持久化 |
| `:core:ui` | 完全自定义主题（背景图/视频壁纸/取色/字体/对比度兜底）、流体背景、玻璃卡、歌词视图 |
| `:core:customsource` | 落雪式 JS 自定义源：QuickJS 沙箱引擎 + 脚本生命周期（唯一允许 JS 引擎的模块） |
| `:feature:search` | 搜索页（历史、联想、分页、重试、8 平台切换与能力标注） |
| `:feature:player` | 播放页（景深模糊滚动歌词、频谱、31 段 EQ、评论、五档音质、增益）、MiniPlayer、队列页 |

## 关键设计
1. **队列即 playlist**：每首歌一个 `MediaItem`，通知栏/锁屏/蓝牙的上一首下一首是原生能力。
2. **播放地址懒解析**：`MediaItem` 用 `yieyu://song/{id}`，真正 open 时才经
   `ResolvingDataSource` → `PlayUrlProvider` 换取真实地址并缓存，播放器零网络依赖。
3. **状态单向流**：`MusicPlayer.state: StateFlow<PlaybackState>` → ViewModel Intent → Reducer → Compose。
4. **音频抽头**：`SpectrumAudioProcessor`（`BaseAudioProcessor`）在音频线程把 PCM16 交给
   `SoundTap`/C++ 会话（EQ/混响/环绕/黑胶/HRTF/增益），FFT 频谱由 UI 线程取；
   抽头异常自动熔断退化为字节直传，输出等长、不吃声音。

## 热更新（配置级）与 R8

**热更新只热更配置，不热更代码** —— 这不是 Tinker，也不需要任何 hook 框架：

| 能靠远程配置改 | 在哪 |
| --- | --- |
| 解析服务地址（换 c.wwwweb.top / 自建网关） | `remote/config.json` → `baseUrl` |
| 客户端搜索总开关（上游挂了先关掉） | `searchEnabled` |
| 设置页公告 | `note` |
| 最低音质限制 | `minQuality` |
| 备用 API Key | `apiKey`（一般留空） |

- 地址：仓库里的 [`remote/config.json`](remote/config.json)，通过
  `https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/main/remote/config.json` 拉取
  （可在 `gradle.properties` 用 `remoteConfigUrl=...` 覆盖）
- 时机：App 启动后台拉一次 + 设置页「检查更新」手动拉
- 安全：只接受已知字段、https、≤64KB；解析/校验失败就用上一次成功的，再不行用内置默认值
- 显示：设置页「热更新（远程配置）」卡片会显示版本、上次检查时间、当前公告

**R8**：`release` 已打开 `isMinifyEnabled + isShrinkResources`，
规则在 `app/proguard-rules.pro`（`@Serializable`、JNI `native <methods>`、枚举 `valueOf`、崩溃页）。
CI 每次推送都会跑 `assembleRelease`——因为漏 keep 通常表现为**运行时崩**而不是编译错。
正式签名与防泄漏加固的说明由防泄漏批次补充（当前 release 仍为 debug 签名，见 `RELEASE.md`）。

## C/C++ 音频引擎（JNI）

`:core:native` 里三块纯 C/C++，全部接在真实链路上，不是摆设：

| 文件 | 语言 | 干什么 | 接在哪 |
| --- | --- | --- | --- |
| `fft_spectrum.cpp` | C++ | radix-2 FFT + Hann 窗 + dB 映射 | `SpectrumAudioProcessor` 每 50ms 抽一次 PCM → JNI → 32 根柱子 |
| `pcm_utils.c` | C11 | 硬限幅 / **软限幅**（tanh 近似，gain>1 不削成方波）/ 峰值电平 | 播放链路每个音频回调 |
| `audio_session.cpp` + `dsp/` | C++ | 会话式处理：31 段 EQ、黑胶、环绕、算法/卷积混响、升频、HRTF（Steam Audio 可选链接，缺 SDK 如实报不可用）；DSP 三波：人声消除/增强、EBU R128、假无损鉴别、波形/静音裁剪、耳机校正 EQ、Crossfeed、四段压缩+激励、声码器变调、去削波/降噪、BPM/调性检测、动态范围扩展等 | `NativeAudioSession` ← `NativeSoundTap` ← 抽头 |
| `lrc_parser.c` | C11 | LRC 解析（多时间标签、`[offset:±ms]`、按时间排序） | `NativeLyricParser` → 歌词页；译文同样走它再按时间对齐 |

**实时安全**（第 8 轮改的）：

- 原来 FFT 每次调用都 `new` 两个 `std::vector`（音频线程上 malloc）→ 改成 `thread_local` 复用缓冲，稳态**零分配**
- 原来 `g_pcm` / 歌词结果都是**全局单例**，音频线程与 UI 线程并发会互相踩 → 全部改 `thread_local`
- `fft_size` 现在会被收成 2 的幂（radix-2 的硬要求，旧实现没校验）
- 增益 > 1 时走软限幅：0.8 满量程内保持线性，超出按 `tanh` 压缩，音量抬起来但不会刺耳

**怎么验证**：JNI 仪器测试（`core/native/src/androidTest`）跑在 **CI 的 x86_64 模拟器**上
（`native` job）：so 加载、FFT 峰值、限幅/软限幅、EQ/混响/环绕/HRTF、并发销毁、LRC offset/多标签。
应用内自检行已删除（假无损鉴别已以 C++ 新实现回归，见功能清单），不再有运行时统计外写；熔断只留在抽头内部。

## 音乐来源：搜索在客户端，解析多通道

核心分工：**搜索全部在客户端完成；把歌 id 解析成直链有三条通道**——
客户端直连各平台官方接口（酷狗/哔哩匿名、QQ/汽水登录后）、
解析网关（IKUN 系或 LX-Source，API + key，用户自配）、
JS 自定义源（落雪式脚本在 QuickJS 沙箱里取链）。通道按平台能力自动选，
不绕过付费/地区/风控。

### 一、搜索 / 歌词 / 封面（客户端，不需要密钥）

8 个平台各有客户端 Provider（能力见下方平台表）；以网易云为例，
直接打公开接口（`https://music.163.com`，带浏览器 UA + Referer）：

| 用途 | 接口 | 实测 |
| --- | --- | --- |
| 搜索 | `GET /api/search/get?s=&type=1&limit=&offset=` | 200，命中 301 条 |
| 封面 | `GET /api/song/detail?ids=[...]` | 200（搜索只给 picId，这里批量补一页的封面） |
| 歌词 | `GET /api/song/lyric?id=&lv=-1&kv=-1&tv=-1` | 200，1400+ 字符 |
| 联想 | `GET /api/search/suggest/web?s=` | 200 |

代码：`core/network/source/NeteaseApi.kt`（解析是纯函数，单测直接喂 JSON）。

### 二、解析直链（网关通道，需要 BASE_URL + API Key；直连/自定义源通道见平台表）

`core/network/source/ResolveClient.kt` 会自动识别两种后端（按 base+key 缓存 5 分钟）：

**1. IKUN 系（`https://c.wwwweb.top` 这种）**
```
POST {base}/app/getUrl
body {platform:"wyy", musicId:"1431292823", quality:"320k"}
→    {code:200, url:"http://m8.music.126.net/….mp3", ekey:"", quality:"320k", _cacheTTL:540}
```
实测：128k / 320k / flac / flac24bit / master **五档全部 200**（`flac24bit` 会回报 `hires`）；
直链换 https 后 `206 audio/mpeg` 可播。

**2. LX-Source 网关（`http://127.0.0.1:1101` 这种）**
```
GET {base}/api/v0/url/{pt}/{id}/{quality}   + X-Request-Key 或 ?key=
→   {code:0|200, data:"<直链>", ext:{qual, expi(秒)}}
```

两种后端都做了这些保护：`data/url` 是占位音频（`…/er/error.mp3`）一律判失败；
`code` 缺失不算成功；`expi` 秒 → 毫秒；拿不到就按
`master→flac24bit→flac→320k→128k` 降档，并**以服务端回报的实际音质为准**。

### 三、设置页只需要两个字段

- **BASE_URL**：`c.wwwweb.top` 或 `127.0.0.1:1101` 都行，**不用结尾斜杠**，没写协议会自动补
- **API_KEY**：解析服务的网关密钥
- 「**测试连接**」会分别验两件事：解析服务能不能用（真拿一首歌试解析）、客户端搜索通不通

### 四、平台选择器（2026-12-12，代码口径，详见 `FEATURE-MATRIX.md` §二）

搜索在客户端完成，各平台一个 `PlatformSearchProvider`；选择器里每项标真实能力，
不会让你选完才发现搜不到/播不了：

| 平台 | 搜索 | 播放 | 歌词/评论 | 限制（如实） |
| --- | --- | --- | --- | --- |
| 网易云 | ✅ 完整 | ✅ 网关解析可播 | ✅ 逐字/译文/罗马音；评论只读 | 发现页目录（推荐/榜单）为网易云专属，入口已明示 |
| QQ 音乐 | 🟡 匿名降级（smartbox）；登录后全量 | 🟡 登录后客户端直连免费曲目；默认解析服务回 403 | ✅ 歌词；评论只读 | 匿名直连被服务端拒绝，不绕过 |
| 酷狗 | ✅ 完整 | 🟡 匿名直连免费曲目；付费需 VIP 登录直连 | ✅ 歌词；评论匿名被拒 | 默认解析服务回 403，直连通道优先 |
| 酷我 | ✅ 完整 | ✅ 网关解析可播 | ✅ 歌词；评论只读 | — |
| 汽水 | ✅ 单曲直搜 | 🟡 匿名部分曲目只有 30–60 秒试听（时长校验拦截）；扫码登录后直连完整版 | ❌ 无歌词/评论 | 网关直链为 CENC 加密不可播，走直连明文流 |
| 哔哩哔哩 | ✅ 视频搜索 | ✅ 匿名直连音频流（含多 P） | 🟡 仅热门评论；无歌词 | Hi-Res 需大会员登录 |
| JOOX | 🟡 已接入 web_search（降级） | 🟡 已接入直连取链 | ❌ | 地区限制：服务端按 IP 判版权，大陆出口恒空，登录也绕不过；需服务区网络+服务区账号 |
| 番茄听书 | ❌ 未接入 | ❌ 未接入 | ❌ | 无 Web 面 + 设备风控，无匿名/登录路径；仅粘贴分享链接导入单曲元数据，播放靠跨平台同曲匹配换源 |
| JS 自定义源 | — | 🟡 落雪式脚本，QuickJS 沙箱 | 脚本能力而定 | 脚本只能发受限网络请求，不碰文件/账号 cookie/反射 |

发现页目录（推荐歌单/排行榜）是网易云专属，入口与标题都已明示。
远程配置可用 `disabledSearchPlatforms` 按平台关搜索。

平台登录（设置→平台账号）：网易云/QQ/酷狗/哔哩哔哩支持跳转+扫码，酷我只跳转，
汽水只扫码（实验性），JOOX 只跳转（地区限制下收益有限），番茄无可用登录路径。
cookie 加密存本机、只注入对应平台域名，绝不发给解析网关、不进备份；
登录解锁 QQ 全量搜索与直连、汽水完整版、网易云/QQ/酷狗/酷我/哔哩个人歌单同步。
登录链（ptlogin/扫码签名/WebView cookie 提取）仍待真机逐平台验证。
歌曲评论只读：网易云/QQ/酷我可读、哔哩哔哩仅热门，酷狗匿名被拒、其余平台如实标暂无。

## 功能清单（摘要，权威版见 `FEATURE-MATRIX.md` §三）

- **检索与发现**：8 平台搜索+联想+历史/热词、发现页/在线歌单/专辑/歌手页、
  歌单链接导入（含番茄分享链接）、歌词搜索、跨平台同曲换源、失效检测替换、
  智能续播/情绪电台、歌曲识别（只认本机曲库指纹，非云端识曲）。
- **播放**：五档音质自动降档、保调倍速/变调 ±6 半音、定时关闭/睡眠淡出/音乐闹钟、
  A-B 循环、反向播放、播客模式、DLNA 投屏、双耳双歌、省流量封顶+流量报告。
  一起听歌未做（需中继服务器，用户暂无部署条件）。
- **音效 DSP（C/C++ 三波）**：31 段 EQ+预设导入导出、卷积/算法混响、环绕、
  黑胶/胆机、人声消除/增强（STFT 掩蔽，非 AI 分离）、EBU R128、假无损鉴别、
  波形进度条、耳机校正 EQ（AutoEq，标注测量来源）、Crossfeed、四段压缩+激励、
  声码器变调、去削波/降噪、升频、BPM/调性检测、专业频谱/相位分析、调音器+节拍器、
  8D 旋转、空间声场手动定位、听力保护/听力测试个人 EQ、练歌模式、和弦显示。
- **高级七项**：房间声学修正（扫频测量+校正曲线，手机麦克风近似）、
  USB DAC 直通、DSD 播放、音乐厅卷积 IR 库、动态范围扩展、
  头追空间音频、个人 HRTF（参数化模型）。边界见下方已知限制。
- **歌词**：逐行/逐字/译文/罗马音/拼音/合唱双色、景深模糊滚动、校准工具、
  桌面歌词四版式（触摸穿透）、Lyricon 状态栏歌词、迷你播放器歌词行、
  歌词壁纸/视频分享/情绪曲线、时间戳笔记、听歌日记、心情日历。
- **资料库与文件**：收藏/最近（可删可清）/自建歌单/自定义封面、分享码/二维码、
  时间胶囊/时光机、封面墙、时间线回放、歌手关系图、年度报告、成就、
  本地音乐（SAF 目录扫描+文件管理器打开）、指纹去重、下载（断点续传/选音质）、
  智能离线缓存、铃声剪辑、标签/封面编辑、无损转码、高清录音机。
- **外观与系统**：完全自定义主题（唯一模式，无预设/不跟随系统；背景图/视频壁纸、
  字体插件式下载完整字库含楷体）、首页问候+签名入场动画（不可跳过）、
  MediaStyle 通知/锁屏/蓝牙、小部件、Android Auto、蓝牙设备 EQ/音量档案、
  敲击/摇一摇/耳机断开/隔空挥手切歌（默认关）、番茄专注、应用内更新检查、
  远程配置热更新（只热更配置）、崩溃日志本地分享、备份导出/导入（校验和+预览，
  cookie/密钥/直链/文件路径不进备份）。本 App 无卡密/授权系统。

## 已知限制（如实标注，详见 `FEATURE-MATRIX.md` §四）

1. **平台边界**：JOOX 地区限制（大陆出口恒空）；番茄无直连（分享链接+同曲匹配）；
   QQ/汽水/酷狗付费内容依赖用户自己账号权益，不绕过付费。
2. **HRTF 是可选链接**：Steam Audio .so 不进仓库，缺失时编 stub 并如实报不可用；
   个人 HRTF 是参数化近似（头围/耳廓参数），不是实测 HRTF 卷积。
3. **头追测的是手机**：姿态来自手机 game rotation vector（无耳机 IMU），
   手机与头同向转动时等价；重启不自动恢复开启。
4. **USB 直通非硬件独占**：Android 公开 API 拿不到独占通道，仍走系统混音；
   做到的是路由钉 DAC、旁路本 App 全部音效、源采样率在 DAC 能力内不重采样。
5. **DSD 条件**：默认转 176.4kHz PCM 播放（多声道只取前两声道，DST 不支持）；
   DoP 需直通生效 + DAC 报告载波率与 24bit + Android 12+，缺一不可用并明说原因。
6. **淡入淡出/无缝是近似**：单播放器串行音量包络 + 预解析预缓冲，
   不是双播放器真混音/真 gapless。
7. **真模糊需 API 31+**；锁屏歌词无公开 API（靠媒体会话 extras，显示由系统决定）；
   耳机入耳检测用音频路由在位代替；隔空手势只在设置页停留时运行。
8. **真机验证未覆盖**：平台登录链、Android Auto/小部件、DLNA 设备兼容、
   各 ROM 锁屏样式、长跑稳定性等（见 `PROJECT.md` 待办）。

## 构建与验证
```bash
gradle wrapper --gradle-version 8.11.1   # 仓库不含 wrapper jar
./gradlew :app:assembleDebug             # release 已开 R8（minify + shrinkResources）
./gradlew test                           # JVM 单测
./gradlew :core:native:connectedDebugAndroidTest   # JNI 仪器测试（需模拟器/真机）
sh scripts/preflight.sh                  # 结构/红线不变量 + 静态自检（纯文本检查，不能替代编译）
sh scripts/selfcheck.sh --selftest    # 静态规则自测
```
CI：`.github/workflows/android.yml` —— `compile` / `formal`（形式化验证门禁，
仅正式版 tag `v*` 跑、测试版不跑，可复用调用 `formal.yml`，
三条不全绿不出正式包）/ `release` / `native`（仪器测试）/
`test` 五个 job，共用 `.github/actions/setup`
（JDK17 + Gradle 8.11.1 + SDK35/NDK/CMake + 生成 wrapper）。
APK 里**不打包任何 API Key**，只在构建时注入默认 baseUrl。详见 `BUILD.md`、`HANDOFF.md`。
