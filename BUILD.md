# 构建与验证指南

## 环境
| 项 | 要求 |
| --- | --- |
| JDK | 17 |
| Gradle | 8.11.1（`gradle/wrapper/gradle-wrapper.properties` 已钉版本） |
| Android SDK | compileSdk 35 / build-tools 35.0.0 |
| NDK | r26（`26.1.10909125`） |
| CMake | 3.22.1 |
| minSdk | 24 |

## 生成 wrapper
仓库不提交 `gradle-wrapper.jar`，二选一：
```bash
gradle wrapper --gradle-version 8.11.1     # 有 gradle 的机器
# 或用 Android Studio 打开工程，它会提示生成
```

## 常用命令
```bash
sh scripts/preflight.sh        # 不变量：catalog 引用/包名/括号/JNI 符号/红线/接口实现 + 静态自检 + 审计
./gradlew :app:assembleDebug   # 调试包
./gradlew :app:assembleRelease # R8 包（minify + shrinkResources），当前用 debug keystore 签名
./gradlew test                 # 单元测试（各模块）
./gradlew :core:native:connectedDebugAndroidTest   # JNI 仪器测试（需真机/模拟器）
```

## CI
`.github/workflows/android.yml` 四个 job（`compile` / `release` / `native` / `test`），
共用 `.github/actions/setup`（JDK 17 + Gradle 8.11.1 + SDK 35/NDK/CMake + 生成 wrapper）：
1. `compile`：preflight 快速闸门 + `assembleDebug`（不含 R8）
2. `release`：`assembleRelease`（R8 + 资源压缩，漏 keep 多为运行时崩，故每次推送都跑）
3. `native`：x86_64 模拟器跑 `:core:native` + `:core:player` 仪器测试
4. `test`：`./gradlew test` JVM 单测
产物与报告以 workflow 的 artifact 配置为准；正式签名/防泄漏说明待防泄漏批次补充。

## 已踩过的坑（改代码前先看）
1. **Hilt 插件 id** 必须是 `com.google.dagger.hilt.android`（点号，不是冒号）
2. **`AudioFormat` 是嵌套类**：`androidx.media3.common.audio.AudioProcessor.AudioFormat`
3. **Media3 1.4 的 `queueInput` 返回 Unit**，实现方必须自己 `inputBuffer.position(limit)` 声明已消费
4. **JNI 类必须 keep**（`core/native/proguard-rules.pro`），否则 R8 改名后 `UnsatisfiedLinkError`
5. **`Java util.Base64` 需要 API 26**，minSdk 24 必须用 `android.util.Base64`
6. `:app` 需要 `hilt-navigation-compose`（`hiltViewModel`）与 `coil-compose`（`AsyncImage`）
7. 网易流地址是 `http://`，实测换 `https://` 同样可播，代码里统一改写

## 已知限制（构建相关；平台/功能限制见 `FEATURE-MATRIX.md` §四）
- 解析通道三条：客户端直连官方接口 / 网关（IKUN 系或 LX-Source，用户自配 BASE_URL+API_KEY）/
  JS 自定义源沙箱。网关没跑或密钥错时，设置页「测试连接」会分别验解析与搜索并明确报错。
- 平台状态：网易云/酷我全通，酷狗/哔哩匿名直连，QQ/汽水登录直连，
  JOOX 地区受限，番茄分享链接+同曲匹配（详见 README 平台表）。
- 下载（离线）已实现（SAF 目录、断点续传、音质选择）；本地音乐走 SAF 目录扫描，
  不用 MediaStore。
- release 已开 R8（`isMinifyEnabled + isShrinkResources = true`），当前仍 debug 签名；
  正式签名与防泄漏加固待防泄漏批次补充，本文不预写结论。
- Steam Audio .so 不进仓库：构建前 `scripts/fetch-steamaudio.sh` 下载+校验，
  取不到编 stub，HRTF 如实报不可用（不伪造）。

## 首轮构建最可能踩的坑（按概率排序）

| 症状 | 原因 | 处理 |
| --- | --- | --- |
| `Unresolved reference: AnimatedVisibility / Canvas / LazyColumn` | 只靠 material3 的传递依赖 | 已在 `core:ui`/`feature:*`/`app` 显式声明 `compose-foundation`、`compose-animation` |
| `Unresolved reference: viewModelScope` | `lifecycle-viewmodel-ktx` 只在 `:core:mvi` 里 | 已在 `:app` 显式声明 |
| `[Hilt] MissingBinding ... MusicApiService / PlayUrlProvider` | 绑定写在了错误的 `Component`（应为 `SingletonComponent`） | 检查 `@Binds` 所在 `@InstallIn` |
| `Unresolved reference: setAudioProcessorChain` 之类 | 依赖代数不对（`media3` 必须 1.4.1） | 已在 `libs.versions.toml` 钉死；1.4.1 的签名已逐个核对过 |
| `NDK not configured` / `C/C++ debug|x86` | CI 环境缺 NDK/CMake | `.github/actions/setup` 已装 NDK 26.1.10909125 + CMake 3.22.1 |
| `UnsafeOptInUsageError` | lint 检查 Media3 的 `@UnstableApi` | `core:player`/`core:native` 已在 `lint { }` 里禁用该项 |
| `Class ... is not a valid Hilt Android entry point` | `@AndroidEntryPoint` 的类没在 Manifest 里，或 app 没应用 hilt 插件 | 检查 `app/build.gradle.kts` 的 `alias(libs.plugins.hilt)` |
| App 里搜索报「密钥验证失败」 | 密钥错，或用了 `X-Api-Key` 这个头名 | 设置页：「测试连接」会分别验地址和密钥；头名保持 `X-Request-Key` |
| App 里搜索报「连不上网关」 | 网关没跑 / 端口不是 1101 / 地址带了尾斜杠以外的怪东西 | 地址填 `127.0.0.1:1101` 即可（客户端会自动补 `http://`、去尾斜杠） |
| 单测红但出包成功 | 两边是独立 job，互不阻塞 | 看 `yieyu-test-report` artifact 里的 `index.html` |

**定位技巧**：`./gradlew :app:assembleDebug --continue --stacktrace` 会一次吐出所有模块的错误，
不用「修一个报一个」；CI 里失败还会额外上传 `**/build/reports/**`。

## R8 / 混淆

```bash
./gradlew :app:assembleRelease      # R8 + 资源压缩；产物在 app/build/outputs/apk/release/
```

**R8 的坑基本都是运行时才炸**，所以 CI 每次推送都会出一次 release 包。最容易漏的三类 keep：

| 漏了会怎样 | 规则 |
| --- | --- |
| `SerializationException: Serializer for class 'X' is not found` | `@Serializable` 的 `Companion` / `serializer()` 规则（已写） |
| `UnsatisfiedLinkError: No implementation found` | `-keep class com.yieyu.core.nativebridge.**` + `native <methods>`（已写） |
| 枚举反序列化变 null / 崩 | `valueOf` / `values` 的 `-keepclassmembers`（已写） |

## 热更新（远程配置）

```bash
# 拉到什么取决于 BuildConfig.REMOTE_CONFIG_URL（默认指向仓库里的 remote/config.json）
curl -s https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/main/remote/config.json
```

改仓库里的 `remote/config.json` 再 push，线上 App 下次启动（或点「检查更新」）就生效。
只支持配置字段，不支持下发代码。

## C/C++（JNI）怎么验

```bash
./gradlew :core:native:externalNativeBuildDebug     # 只编译 .so（最快发现 C/C++ 编译错）
./gradlew :core:native:connectedDebugAndroidTest    # 真机/模拟器跑 JNI 仪器测试（项数以 CI 为准）
```

CI 里由单独的 `native` job 用 x86_64 模拟器跑（`reactivecircus/android-emulator-runner`），
所以 `abiFilters` 必须包含 `x86_64`（当前：arm64-v8a / armeabi-v7a / x86_64）。

常见坑：

| 症状 | 原因 |
| --- | --- |
| `UnsatisfiedLinkError: No implementation found for ...` | JNI 函数名与 Kotlin 的 `external fun` 不匹配（包名/类名/方法名三者拼出来），`scripts/preflight.sh` 的第 4 项会做双向校验 |
| R8 之后 native 崩 | `core/native/proguard-rules.pro` 里有 keep，别删 |
| 模拟器上 `no implementation` 但真机正常 | `abiFilters` 少了 x86_64 |

## CI 结构（2026-12-12）
```
compile job: checkout → preflight → setup(JDK17/Gradle/SDK/NDK) → assembleDebug --continue
release job: checkout → setup → assembleRelease（R8）
native  job: checkout → setup → x86_64 模拟器跑 native+player 仪器测试（启动抖动自动重试一次）
test    job: checkout → setup → ./gradlew test --continue → 上传测试报告(always)
```
四 job 并行、互不阻塞；`.github/actions/setup` 是共用的 composite action（避免环境漂移）。
APK 不打包任何 API Key，只在构建时注入默认 baseUrl。

