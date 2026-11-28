# 首次构建指南（P0）

## 环境
| 项 | 要求 |
| --- | --- |
| JDK | 17 |
| Gradle | 8.11.1（`gradle/wrapper/gradle-wrapper.properties` 已钉死） |
| Android SDK | compileSdk 35 / build-tools 35.x |
| NDK | r26+（AGP 默认；不满意就在 `core/native/build.gradle.kts` 写 `ndkVersion = "26.1.10909125"`） |
| CMake | 3.22.1（SDK Manager 里装） |
| minSdk | 24 |

## 生成 wrapper（仓库里没有 jar）
任选其一：
```bash
# A. 有 gradle 的机器
gradle wrapper --gradle-version 8.11.1
# B. Android Studio 打开工程 -> 它会提示生成 wrapper
```

## 构建
```bash
./gradlew :app:assembleDebug          # 首次会编译 C/C++ -> libyieyu_native.so
./gradlew :app:installDebug
adb logcat -s yieyu:V AndroidRuntime:E
```

## 已知风险点（编译失败先看这里）
1. **`DefaultAudioSink.DefaultAudioProcessorChain`**（`core/player/.../SpectrumRenderersFactory.kt`）
   若这个嵌套类在你的 media3 版本里签名不同，替换成显式实现：
   ```kotlin
   object : AudioSink.AudioProcessorChain {
       override fun getAudioProcessors(): Array<AudioProcessor> = arrayOf(processor)
       override fun applyPlaybackParameters(p: PlaybackParameters) = p
   }
   ```
2. **`BaseAudioProcessor.queueInput`**：必须 `return true` 且输出字节数等于输入，否则管线报 `IllegalStateException`。
3. **`ResolvingDataSource.Resolver`**：`@UnstableApi`，模块里已 `lint { disable += "UnsafeOptInUsageError" }`；如需显式 opt-in 用 `@androidx.annotation.OptIn(UnstableApi::class)`。
4. **JNI 找不到符号**：`UnsatisfiedLinkError` → 检查 C++ 里函数名是否严格等于 `Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeXxx`，以及 `consumerProguardFiles` 是否生效（release 包才会遇到）。
5. **Kotlin 2.0 `kotlinOptions`**：已弃用，只有 warning，不影响构建。
6. **`material-icons-extended`**：体积大，release 由 R8 裁剪。
7. **当前所有 App 侧状态**：`USE_MOCK_API = true`（debug），随便搜个词就有 4 首示例歌能播。

## 冒烟清单
- [ ] 启动不闪退，搜索「夜」出结果
- [ ] 点歌出声，底部 MiniPlayer 出现
- [ ] 点 MiniPlayer 进播放页，频谱柱随音乐跳动
- [ ] 拖进度条 seek 生效，拖动中不回弹
- [ ] 切后台，通知栏有播放/暂停/上一首/下一首，且能切歌
- [ ] `NativeAudioBridge.version` 日志为 `yieyu-audio-engine/1.0 ...`（不是 `native-unavailable`）

## CI（免本机工具链）
`.github/workflows/android.yml` 已配好：
- `build` job：装 JDK17 + SDK35 + NDK r26 + CMake 3.22.1 → 生成 wrapper → `assembleDebug` → `test` → `lintDebug`（首轮不拦），产物 APK / 测试报告 / lint 报告作为 artifact 上传
- `native-check` job：只编 `:core:native`，C/C++ 报错能 2 分钟内定位

推上去点 Run workflow 就能拿到“能不能编译”的答案；报错贴回来我按 job 日志逐条修。

## 已有单元测试（纯函数，run 在 JVM 上）
| 模块 | 文件 | 覆盖 |
| --- | --- | --- |
| `:feature:search` | `SearchReducerTest` | 关键词/提交/结果/失败/点歌 7 例 |
| `:feature:player` | `PlayerReducerTest` | 播放态映射、拖动不回弹、seek 收敛、频谱 5 例 |
| `:core:domain` | `LyricTest` | `lineAt` 边界 + `safeResult` 4 例 |
| `:core:network` | `EntityMapperTest` | 歌曲/主题曲/LRC 解析与排序/空地址异常 6 例 |

运行：`./gradlew test`，报告在 `*/build/reports/tests/testDebugUnitTest/index.html`

## 原生层单独验证（不需要跑 App）
```bash
./gradlew :core:native:connectedDebugAndroidTest   # 插上手机即可
```
7 个用例：so 是否加载、版本串、32 bin 满输出、1kHz 正弦峰值 bin、静音无能量、增益限幅 32767、FFT-1024 单帧耗时（预算 < 2ms）。

## 预编译检查（秒级，手机也能跑）
```bash
sh scripts/preflight.sh     # 或 ./scripts/preflight.sh
```
CI 里已作为 `preflight` job 跑在最前面，失败直接终止，不用等 Gradle 启动。
覆盖 10 项不变量：catalog 引用完整、包名/目录一致、括号平衡、**JNI 符号双向匹配**、
settings 与模块目录一致、三条架构红线（无 MediaStore / 无 JS / 无 LiveData）、
ExoPlayer 仅存在于 `:core:player`、Manifest 组件类存在。

`scripts/check_impl.sh` 单独可跑，查 4 类“漏 override 必挂”的整性问题：
MusicPlayer 全成员、Reducer 的 reduce、ViewModel 的 reducer、AudioProcessor 的 queueInput。
