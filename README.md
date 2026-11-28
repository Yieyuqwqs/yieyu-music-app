# YieYu Music（com.yieyu.musicplayer）

在线音乐播放器：Kotlin + Compose + Media3 + Retrofit + Hilt + Coil + **C/C++ JNI**，
MVI 单向数据流 + Clean Architecture 多模块。

> 个人学习项目：只解析公开网页接口，不内置平台密钥，不绕过付费/版权；勿上架分发。

> **当前状态（2026-11-29）**
> - 客户端**不内置任何平台实现**：`MusicApiService` 的唯一实现是 `RemoteMusicApiService`，
>   它只请求 `{BASE_URL}/search|url|lyric|suggest`。
> - **服务端已就绪**：`server/bff.js`（单文件 Node，零依赖，已实测搜索/取流/歌词/联想全通）。
>   跑起来 → App「设置」页填 `BASE_URL` → 立刻能搜歌。用法见 [server/README.md](server/README.md)。
> - 代码**还没成功编译过一次**（本机无 JDK/SDK，靠 GitHub Actions 出包）；
>   文档里凡是「已验证」都标明是 curl 实测还是 App 实测，别混。

## 红线自查
| 红线 | 落地方式 |
| --- | --- |
| 不扫描本地（禁 MediaStore） | 无 MediaStore、无本地媒体权限，全部网络 |
| 无 JS 引擎 | 无 WebView/QuickJS/Rhino；歌词由 **C 代码**解析，频谱由 **C++ FFT** 计算 |
| 不参考落雪音乐 | 结构、命名、接口契约原创 |
| 不用老旧 MVVM | 无 LiveData；单一 UiState + Intent + 纯函数 Reducer |
| UI 不碰 ExoPlayer | ExoPlayer 仅存在于 `:core:player`，`internal` 只给 MediaSessionService |

## 模块
| 模块 | 职责 |
| --- | --- |
| `:app` | 路由（搜索/歌单/下载/播放/队列）、三 Tab、导航、通知权限 |
| `:core:domain` | 纯 Kotlin：Model、Repository/端口、UseCase、`PlaybackCodec` |
| `:core:mvi` | `UiState` / `MviIntent` / `MviEffect` / `Reducer` / `MviViewModel` |
| `:core:network` | **LX-Source 网关适配（`lxs/`）**、收藏/历史/来源配置 |
| `:core:native` | **C**（增益、LRC 解析）+ **C++**（FFT 频谱、JNI）+ 音频抽头 |
| `:core:player` | ExoPlayer 封装、MediaSessionService、懒解析 URL、DataStore 持久化 |
| `:core:ui` | 主题（墨蓝+朱砂）与水墨雪景背景（纯 Canvas 绘制） |
| `:feature:search` | 搜索页（历史、联想、分页、重试、平台切换） |
| `:feature:player` | 播放页（滚动歌词、频谱、五档音质、增益）、MiniPlayer、队列页 |

## 关键设计
1. **队列即 playlist**：每首歌一个 `MediaItem`，通知栏/锁屏/蓝牙的上一首下一首是原生能力。
2. **播放地址懒解析**：`MediaItem` 用 `yieyu://song/{id}`，真正 open 时才经
   `ResolvingDataSource` → `PlayUrlProvider` 换取真实地址并缓存，播放器零网络依赖。
3. **状态单向流**：`MusicPlayer.state: StateFlow<PlaybackState>` → ViewModel Intent → Reducer → Compose。
4. **音频抽头**：`SpectrumAudioProcessor`（`BaseAudioProcessor`）在播放线程读 PCM16 → JNI → C/C++，
   既算频谱也做增益，输出等长透传不破坏音质。

## 音乐来源：直连 LX-Source 网关

客户端只认一个网关协议（**LX-Source 1.1.17**，实测就在本机 `127.0.0.1:1101`），
平台差异全部在网关里消化——**因此客户端没有任何平台实现**，加平台只改网关配置。

| 用途 | 接口 | 说明 |
| --- | --- | --- |
| 源清单 | `GET /api/v0/` | 不需要密钥；返回 `{version, source:{wy:[...], kg:null}}` |
| 搜索 | `GET /api/v1/search?pt=wy&t=so&q=&pg=&sz=` | 网关 1.1.17 只有 **wy/kw** 支持搜索 |
| 取流 | `GET /api/v0/url/{pt}/{id}/{quality}` | `data` 是直链字符串，`ext.qual` 实际音质、`ext.expi` 过期**秒** |
| 歌词 | `GET /api/v0/lrc/{pt}/{id}/` | 末尾斜杠不能省（否则 301） |
| 封面 | `GET /api/v0/pic/{pt}/{id}/m` | 搜索条目没封面时兜底 |
| 规范 id | `GET /api/v0/mid/{pt}/{id}/` | 网关报「音乐ID校验失败」时换 id 重试 |

鉴权：**`X-Request-Key: <key>`**（网关 WebUI 自己就是发这个头）。
`?key=` 只是「不方便设请求头」时的兜底，客户端默认不用——密钥不进 URL、不进网关日志。

设置页只需要两样东西：

- **BASE_URL**：随手填 `127.0.0.1:1101` 就行，**不用结尾斜杠**，粘进来带不带 `/api/v0` 都行，
  没写协议会自动补 `http://`（这些归一化都在 `LxProtocol.normalizeBase`）
- **API_KEY**：网关的接口密钥；旁边的「**测试连接**」会先用 `/api/v0/` 验地址、再打一次取流接口验密钥，
  结果直接显示成「✓ 网关 1.1.17 · 音源 wy/kw/kg/mg · 密钥有效」这种一句话

音质：客户端的五档会映射成网关词汇
（`standard→128k`、`exhigh→320k`、`lossless→flac`、`hires→flac24bit`、`master→master`），
拿不到就按 `master→flac24bit→flac→320k→128k` 降档，并**以网关回报的 `ext.qual` 为准**。

## 构建与验证
```bash
gradle wrapper --gradle-version 8.11.1   # 仓库不含 wrapper jar
./gradlew :app:assembleDebug             # release 目前 isMinifyEnabled = false（未开 R8）
./gradlew test                           # 55 个单测
./gradlew :core:native:connectedDebugAndroidTest   # 7 个 JNI 仪器测试
sh scripts/preflight.sh                  # 14 项结构/红线不变量（纯文本检查，不能替代编译）
```
CI：`.github/workflows/android.yml` —— **两个并行 job**：
`apk`（先跑 preflight，再 `assembleDebug --continue`，APK 始终上传）与
`test`（`./gradlew test --continue`，报告始终上传）。两个 job 共用
`.github/actions/setup`（JDK17 + Gradle 8.11.1 + SDK35/NDK/CMake + 生成 wrapper）。
APK 里**不打包任何 API Key**，只在构建时注入默认 baseUrl。详见 `BUILD.md`、`STATUS.md`。
