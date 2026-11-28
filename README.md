# YieYu Music（com.yieyu.music）

在线音乐播放器：Kotlin + Compose + Media3 + Retrofit + Hilt + Coil，MVI + Clean Architecture 多模块。

## 红线自查
| 红线 | 落地方式 |
| --- | --- |
| 不扫描本地（禁 MediaStore） | 无 MediaStore、无读取本地媒体权限，全部走网络 |
| 无 JS 引擎 | 无 WebView / QuickJS / Rhino，歌词用 LRC 正则本地解析 |
| 不参考落雪音乐 | 结构、命名、接口契约原创 |
| 不用老旧 MVVM | 无 LiveData；单一 UiState + Intent + 纯函数 Reducer |
| UI 不碰 ExoPlayer | ExoPlayer 只存在于 `:core:player`，`internal` 暴露给 MediaSessionService，UI 只见 `MusicPlayer.state` |

## 模块
- `:app` — 路由（NavHost）、全局迷你播放条、通知权限
- `:core:domain` — 纯 Kotlin：Model / Repository 接口 / UseCase
- `:core:mvi` — `UiState` / `MviIntent` / `MviEffect` / `Reducer` / `MviViewModel`
- `:core:network` — Retrofit + kotlinx.serialization，含内置 Mock 实现
- `:core:player` — ExoPlayer 封装 + `PlaybackService`(MediaSessionService)
- `:feature:search` — 搜索页
- `:feature:player` — 播放页 + MiniPlayer

## 关键设计
1. **队列即 playlist**：每首歌一个 `MediaItem` 放进 ExoPlayer playlist，
   所以通知栏 / 锁屏 / 蓝牙的上一首下一首是原生能力，UI 不参与。
2. **播放地址懒解析**：`MediaItem` 用 `yieyu://song/{id}`，
   ExoPlayer 真正 open 时才经 `ResolvingDataSource` → `PlayUrlProvider` 换 http 地址并缓存；
   播放器因此零网络依赖。
3. **状态单向流**：`ExoMusicPlayer` 暴露 `StateFlow<PlaybackState>` → ViewModel 派发 Intent → Reducer 收敛 UiState → Compose 渲染。

## 接真实接口（两处）
1. `core/network/build.gradle.kts`：`USE_MOCK_API = false`，并改 `MUSIC_API_BASE_URL`
2. `core/network/.../MusicApiService.kt` 路径参数 + `model/Entities.kt` 字段名（按实际 JSON）

Mock 模式（默认）下：任意关键词都能搜到 4 首示例歌曲，音频来自 SoundHelix 公开示例 MP3。

## 构建
JDK 17 + Gradle 8.9+（AGP 8.7.2 / Kotlin 2.0.21）。
```bash
./gradlew :app:assembleDebug
```

## 验收入口
启动 → 搜索任意词 → 点一首 → 底部出现 MiniPlayer → 点开播放页（封面/信息/进度条可拖/上下首）
→ 切后台点通知栏：播放/暂停/上一首/下一首 均可用。
