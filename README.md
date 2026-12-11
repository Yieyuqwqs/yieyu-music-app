# YieYu Music（com.yieyu.musicplayer）

在线音乐播放器：Kotlin + Compose + Media3 + Retrofit + Hilt + Coil + **C/C++ JNI**，
MVI 单向数据流 + Clean Architecture 多模块。

> 个人学习项目：只解析公开网页接口，不内置平台密钥，不绕过付费/版权；勿上架分发。

> **当前状态（2026-12-11）**
> - 8 平台客户端搜索（网易云/酷我可播；QQ/酷狗解析服务回 403 暂不可播；汽水降级可播、
>   哔哩哔哩只搜不可播；JOOX/番茄未接入，详见下方平台表）；API + key 只负责解析直链
>   （IKUN 系或 LX-Source 网关，自动识别）
> - 平台账号登录已接（设置→平台账号，跳转/扫码按平台而定，cookie 只存本机加密；
>   登录解锁 QQ 全量搜索、网易云个人歌单，不改变 QQ/酷狗解析 403）
> - 完全自定义主题（自选背景图/取色/字体字号行距，遮罩与强调色有对比度兜底；
>   无预设主题、不跟随系统）、歌曲评论（只读）、系统 MediaStyle 媒体通知
> - 2026-12-11 选定的 23 项新功能已落地（变调/定时关闭/淡入淡出/无缝预解析/响度均衡/
>   A-B 循环等，见 `FEATURE-MATRIX.md`）；应用内自检/假无损鉴别/运行时统计链已删除，
>   构建门禁 `scripts/selfcheck.mjs` + `scripts/preflight.sh` 保留
> - C++ 十二项新 DSP（人声分离/EBU R128/波形 seekbar/耳机校正 EQ/交叉馈送/BPM 检测等）
>   已批准待做，尚未实现，不要当成现有功能
> - 设置页两个字段：BASE_URL（**不用填结尾斜杠**）+ API_KEY；旁边有「测试连接」

## 红线自查
| 红线 | 落地方式 |
| --- | --- |
| 不扫描本地（禁 MediaStore） | 无 MediaStore、无本地媒体权限，全部网络 |
| JS 引擎只进沙箱 | QuickJS 仅限 `ALLOW_QUICKJS` 标注的沙箱宿主文件（落雪式自定义源，脚本只能发受限网络请求，不碰文件/账号 cookie/反射）；Rhino 禁；WebView 只用于内嵌平台官方登录页（拿 cookie，`ALLOW_LOGIN_WEBVIEW` 标注文件）；歌词由 **C 代码**解析，频谱由 **C++ FFT** 计算 |
| 不参考落雪音乐 | 结构、命名、接口契约原创 |
| 不用老旧 MVVM | 无 LiveData；单一 UiState + Intent + 纯函数 Reducer |
| UI 不碰 ExoPlayer | ExoPlayer 仅存在于 `:core:player`，`internal` 只给 MediaSessionService |

## 模块
| 模块 | 职责 |
| --- | --- |
| `:app` | 路由（发现/搜索/歌单/专辑/歌手/下载/播放/队列/设置/外观/平台账号/桌面歌词）、导航、通知权限、桌面小部件 |
| `:core:domain` | 纯 Kotlin：Model、Repository/端口、UseCase、`PlaybackCodec` |
| `:core:mvi` | `UiState` / `MviIntent` / `MviEffect` / `Reducer` / `MviViewModel` |
| `:core:network` | **8 平台客户端搜索 + 平台登录 + 评论 + 解析服务（`source/ResolveClient`）**、收藏/历史/歌单/下载/备份/来源配置 |
| `:core:native` | **C**（增益、LRC/yrc 解析）+ **C++**（FFT 频谱、31 段 EQ、黑胶/环绕/卷积混响/升频/HRTF 会话、JNI）+ 音频抽头 |
| `:core:player` | ExoPlayer 封装、MediaSessionService、懒解析 URL、DataStore 持久化 |
| `:core:ui` | 完全自定义主题（背景图/取色/字体/对比度兜底）、流体背景、玻璃卡、歌词视图 |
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

## C/C++ 音频引擎（JNI）

`:core:native` 里三块纯 C/C++，全部接在真实链路上，不是摆设：

| 文件 | 语言 | 干什么 | 接在哪 |
| --- | --- | --- | --- |
| `fft_spectrum.cpp` | C++ | radix-2 FFT + Hann 窗 + dB 映射 | `SpectrumAudioProcessor` 每 50ms 抽一次 PCM → JNI → 32 根柱子 |
| `pcm_utils.c` | C11 | 硬限幅 / **软限幅**（tanh 近似，gain>1 不削成方波）/ 峰值电平 | 播放链路每个音频回调 |
| `audio_session.cpp` + `dsp/` | C++ | 会话式处理：31 段 EQ、黑胶、环绕、算法/卷积混响、升频、HRTF（Steam Audio 可选链接，缺 SDK 如实报不可用） | `NativeAudioSession` ← `NativeSoundTap` ← 抽头 |
| `lrc_parser.c` | C11 | LRC 解析（多时间标签、`[offset:±ms]`、按时间排序） | `NativeLyricParser` → 歌词页；译文同样走它再按时间对齐 |

**实时安全**（第 8 轮改的）：

- 原来 FFT 每次调用都 `new` 两个 `std::vector`（音频线程上 malloc）→ 改成 `thread_local` 复用缓冲，稳态**零分配**
- 原来 `g_pcm` / 歌词结果都是**全局单例**，音频线程与 UI 线程并发会互相踩 → 全部改 `thread_local`
- `fft_size` 现在会被收成 2 的幂（radix-2 的硬要求，旧实现没校验）
- 增益 > 1 时走软限幅：0.8 满量程内保持线性，超出按 `tanh` 压缩，音量抬起来但不会刺耳

**怎么验证**：JNI 仪器测试（`core/native/src/androidTest`）跑在 **CI 的 x86_64 模拟器**上
（`native` job）：so 加载、FFT 峰值、限幅/软限幅、EQ/混响/环绕/HRTF、并发销毁、LRC offset/多标签。
应用内自检行与假无损鉴别已删除，不再有运行时统计外写；熔断只留在抽头内部。

## 音乐来源：搜索在客户端，解析在服务端

这是本项目的核心分工，一句话：**API + key 只负责把歌 id 解析成直链，搜索全部在客户端完成。**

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

### 二、解析直链（服务端，需要 BASE_URL + API Key）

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

### 四、平台选择器（2026-12-11 匿名实测）

搜索在客户端完成，各平台一个 `PlatformSearchProvider`；选择器里每项标真实能力，
不会让你选完才发现搜不到/播不了：

| 平台 | 搜索 | 联想 | 歌词 | 解析（默认服务） |
| --- | --- | --- | --- | --- |
| 网易云 | ✅ | ✅ | ✅ 逐字/译文/音译 | ✅ |
| 酷我 | ✅ https | 降级（小页搜索） | ✅ | ✅（id 传纯数字） |
| 酷狗 | ✅ 仅 http（域名白名单） | ✅ | ✅ 两步 | ❌ 服务回 403，暂不可播 |
| QQ | 降级（smartbox，无专辑/时长/封面） | ✅ | ✅（需 Referer） | ❌ 服务回 403，暂不可播 |
| 汽水 | 降级（经歌单展开） | 降级（歌单标题） | ❌ | ✅（可能带 ekey） |
| 哔哩哔哩 | ✅ 视频搜索 | ✅ | ❌ | ❌ 服务不支持该源 |
| JOOX / 番茄 | ❌ 匿名被登录/人机验证拦 | ❌ | ❌ | ❌ |

发现页目录（推荐歌单/排行榜）是网易云专属，入口与标题都已明示。
远程配置可用 `disabledSearchPlatforms` 按平台关搜索。

平台登录（设置→平台账号）：网易云/QQ/酷狗/哔哩哔哩支持跳转+扫码，酷我只跳转，
汽水只扫码（实验性，服务端实测拒绝），JOOX 只跳转（地区限定），番茄无可用登录路径。
cookie 加密存本机、只注入对应平台域名，绝不发给解析网关；所以登录能解锁
QQ 全量搜索与网易云个人歌单导入，但修不了 QQ/酷狗的解析 403。
歌曲评论只读：网易云/QQ/酷我可读、哔哩哔哩仅热门，酷狗匿名被拒、其余平台如实标暂无。

## 构建与验证
```bash
gradle wrapper --gradle-version 8.11.1   # 仓库不含 wrapper jar
./gradlew :app:assembleDebug             # release 已开 R8（minify + shrinkResources）
./gradlew test                           # JVM 单测
./gradlew :core:native:connectedDebugAndroidTest   # JNI 仪器测试（需模拟器/真机）
sh scripts/preflight.sh                  # 结构/红线不变量 + 静态自检（纯文本检查，不能替代编译）
node scripts/selfcheck.mjs --selftest    # 静态规则自测
```
CI：`.github/workflows/android.yml` —— `compile` / `release` / `native`（仪器测试）/
`test` 四个 job，共用 `.github/actions/setup`
（JDK17 + Gradle 8.11.1 + SDK35/NDK/CMake + 生成 wrapper）。
APK 里**不打包任何 API Key**，只在构建时注入默认 baseUrl。详见 `BUILD.md`、`HANDOFF.md`。
