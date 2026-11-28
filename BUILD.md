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
sh scripts/preflight.sh        # 14 项不变量：catalog 引用/包名/括号/JNI 符号/红线/接口实现
./gradlew :app:assembleDebug   # 调试包（24–25MB）
./gradlew :app:assembleRelease # R8 包（6.4MB），用 debug keystore 签名
./gradlew test                 # 单元测试（domain/network/player/search）
./gradlew :core:native:connectedDebugAndroidTest   # JNI 仪器测试（需真机）
```

## CI
`.github/workflows/android.yml` 只有一个 `apk` job：
1. `actions/cache` 恢复 `~/.android/debug.keystore`（保证每个 run 的 APK 签名一致，可覆盖安装）
2. JDK 17 → 用镜像自带 SDK 补装 platform-35 / build-tools / NDK / CMake
3. `assembleDebug` + `assembleRelease`，随后 `test`（不拦出包）
4. 上传 artifact：两个 APK + `mapping.txt`

## 已踩过的坑（改代码前先看）
1. **Hilt 插件 id** 必须是 `com.google.dagger.hilt.android`（点号，不是冒号）
2. **`AudioFormat` 是嵌套类**：`androidx.media3.common.audio.AudioProcessor.AudioFormat`
3. **Media3 1.4 的 `queueInput` 返回 Unit**，实现方必须自己 `inputBuffer.position(limit)` 声明已消费
4. **JNI 类必须 keep**（`core/native/proguard-rules.pro`），否则 R8 改名后 `UnsatisfiedLinkError`
5. **`Java util.Base64` 需要 API 26**，minSdk 24 必须用 `android.util.Base64`
6. `:app` 需要 `hilt-navigation-compose`（`hiltViewModel`）与 `coil-compose`（`AsyncImage`）
7. 网易流地址是 `http://`，实测换 `https://` 同样可播，代码里统一改写

## 已知限制
- 匿名访问网易接口：多数歌曲只能拿到 128k（部分可 320k），无损/hires/master 需要登录态
- QQ/酷狗/酷我/咪咕：未实现签名算法，选择器里禁用
- 下载（离线）功能尚未实现，Tab 中是占位说明
