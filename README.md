# YieYu Music（com.yieyu.musicplayer）

在线音乐播放器：Kotlin + Compose + Media3 + Retrofit + Hilt + Coil + **C/C++ JNI**，
MVI 单向数据流 + Clean Architecture 多模块。

> 个人学习项目：只解析公开网页接口，不内置平台密钥，不绕过付费/版权；勿上架分发。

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
| `:core:network` | Retrofit + kotlinx.serialization、网易云适配、收藏/历史/来源配置 |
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

## 音乐来源（已实测）
网易云「明文接口」，本机 curl 验证通过：
| 用途 | 接口 |
| --- | --- |
| 搜索 | `GET /api/search/get?s=&type=1&limit=&offset=` |
| 详情（封面/时长） | `GET /api/song/detail?ids=[...]` |
| 取流 | `GET /api/song/enhance/player/url?ids=[id]&br=` |
| 歌词 | `GET /api/song/lyric?id=&lv=-1&kv=-1&tv=-1` |
| 联想 | `GET /api/search/suggest/web?s=` |

- 音质五档：`128k / 320k / FLAC / FLAC 24bit / Master`（映射 `br`；匿名多数只能拿 128k~320k，无损需登录）
- 返回的 `http://` 流地址统一改写为 `https://`（实测 206 `audio/mpeg` 可播）
- 平台选择器里 QQ/酷狗/酷我/咪咕 明确标注「待接入」——它们的签名算法未实现，不做假功能

## 构建与验证
```bash
gradle wrapper --gradle-version 8.11.1   # 仓库不含 wrapper jar
./gradlew :app:assembleDebug             # 或 :app:assembleRelease（已开 R8）
./gradlew test                           # 30+ 单测
./gradlew :core:native:connectedDebugAndroidTest   # 7 个 JNI 仪器测试
sh scripts/preflight.sh                  # 14 项结构/红线不变量
```
CI：`.github/workflows/android.yml`（单 job：JDK17 + SDK35 + NDK r26 → assembleDebug/Release → 上传 APK，
并缓存 debug keystore 保证每次签名一致）。详见 `BUILD.md`、`STATUS.md`。
