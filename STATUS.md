# 项目状态（交接单）

> 生成时间：2026-11-28 · 本轮结束位置：等待首次编译结果

## 一句话
代码与自动化检查已就绪，**唯一缺口是一次真实构建**——本机（Android 手机）无 JDK/SDK/NDK，无法执行。

## 已验证（自动化，可复现）
```bash
sh scripts/preflight.sh     # 14 项，全绿
```
| # | 检查 | 结果 |
|---|---|---|
| 1 | version catalog 引用完整（39 accessor） | ok |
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
| `:core:network` | Retrofit + 实体 + Mock（`USE_MOCK_API`） | `MusicApiService.kt` `mock/MockMusicApiService.kt` |
| `:core:native` | **C + C++ + JNI**：FFT 频谱、增益、抽头接线 | `fft_spectrum.cpp` `pcm_utils.c` `native_bridge.cpp` `NativeAudioBridge.kt` `SpectrumAudioProcessor.kt` |
| `:core:player` | ExoPlayer 封装、MediaSessionService、懒解析 URL | `ExoMusicPlayer.kt` `service/PlaybackService.kt` `audio/SpectrumRenderersFactory.kt` |
| `:feature:search` | 搜索页（MVI） | `SearchScreen.kt` |
| `:feature:player` | 播放页 + MiniPlayer + 频谱柱 | `PlayerScreen.kt` `SpectrumBar` `MiniPlayer.kt` |

## 解锁下一步只需一条命令
```bash
tar -xzf yieyu-music.tar.gz && cd yieyu-music
gradle wrapper --gradle-version 8.11.1
./gradlew :app:assembleDebug --stacktrace
```
或推 GitHub：`preflight` → `build` 两个 job。

## 拿到日志后的执行顺序
1. 修编译错误（含 `DefaultAudioProcessorChain` 备用写法）
2. `./gradlew :core:native:connectedDebugAndroidTest` 验 native（7 例）
3. `adb logcat -s yieyu-native:V` 验启动自检
4. 真机冒烟：搜索 → 播放 → MiniPlayer → 播放页拖进度 → 通知栏切歌 → 频谱柱
5. P0-3 lint → P1-1 歌词页 → P1-2 队列/播放模式 → P1-3 搜索体验 → P1-4 音质/增益 → P2-4 release → P3 持久化
