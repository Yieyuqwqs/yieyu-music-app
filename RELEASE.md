# 发布策略（测试仓 → 公开版）

> 结论先行：**双仓方案**。开发仓保持私有，另开一个"只放产物"的公开仓。
> 不公开源码**不等于**别人拿不到代码——Kotlin 反编译门槛极低，
> R8 只让代码难读，不让人看不到。所以真正的保密线是：**客户端里不能有秘密**。
>
> 状态同步（2026-12-12）：功能面已含 8 平台直连/登录、JS 自定义源、C++ DSP 三波、
> 新功能三批 65 项、高级七项（权威清单 `FEATURE-MATRIX.md`）；本 App 无卡密/授权系统。
> 正式签名与防泄漏加固由防泄漏批次负责，本文相关段落待其补充，不预写结论；
> 当前 release 仍为 debug 签名 + R8（minify/shrinkResources 已开）。

## 一、两个仓库

| 仓库 | 可见性 | 放什么 | 用途 |
| --- | --- | --- | --- |
| `yieyu-music-app`（现有） | **Private** | 全部源码、`design/`、`HANDOFF.md`、CI、测试 | 开发与调试 |
| `yieyu-music-release`（新建） | Public | 只有 APK + `CHANGELOG.md` + `THIRD-PARTY-NOTICES.md` + 签名指纹 | 分发给用户 |

测试结束后对开发仓做两件事：
1. Settings → 转 Private（**不要用 Archive**：Archive 是只读，以后还得改）
2. 在 README 顶部写清"本仓库为开发仓，正式版请前往 release 仓"

## 二、切公开版之前必须做完的四件事

| # | 事项 | 为什么 |
| --- | --- | --- |
| 1 | **客户端里不留秘密**：解析服务地址改成用户自填（已有 `BASE_URL` 设置项），默认值可选留空 | 反编译就能看到默认地址，等于把服务暴露给所有人 |
| 2 | 第三方许可证页（设置 → 关于 → 开源许可）✅ 已落地 | Steam Audio 是 Apache-2.0（保留 NOTICE）、字体 OFL（随分发附许可全文，字体本身插件式下载不打包）、Media3/Compose/Coil 等 Apache-2.0 要求声明；全文在 `app/src/main/assets/licenses/` |
| 3 | 正式签名（keystore 放 GitHub Secrets，不进仓库）⏳ 待防泄漏批次 | debug 签名不能发；`storeFile` 必须来自环境变量（细节待该批次补充） |
| 4 | Release 工作流：打 tag → 构建 release APK → 上传 + 输出 SHA-256 ⏳ 待防泄漏批次 | 用户能校验包没被动过（CI 现有 `release` job 只验 R8 构建） |

## 三、扫出来的实际情况（2026-11-30 首扫，2026-12-12 复核）

| 检查项 | 结果 |
| --- | --- |
| 硬编码密钥 / token | ✅ 没有（APK 不打包 API Key；平台 cookie 只存本机加密、不进备份） |
| 硬编码服务器地址 | ⚠️ `RemoteApiSettingsImpl.DEFAULT_BASE_URL = https://c.wwwweb.top` 仍在（用户可在设置页改）；远程配置 `remote/config.json` 也可下发地址 |
| 签名配置 | ⚠️ release 仍用 debug `signingConfig`；正式签名待防泄漏批次 |

处理方式：
- `DEFAULT_BASE_URL` **保留**（用户开箱即用），但在发布说明里写清"这是公共解析服务，可自行替换"
- 如果哪天这个服务变成你自己的私有资源，就把它挪到"首次启动由用户填写"

## 四、需要提前想好的取舍

**为什么不直接开源？**
- 能开源的部分（DSP 内核、EQ、味精）确实是加分项，社区能帮修 bug；
- 但音源解析这块有法律灰区，开源等于公开教人怎么绕，风险更大。

**折中方案（推荐）**：release 仓放 APK，同时把**纯 DSP 子集**单独开源成一个库
（例如 `yieyu-dsp`：EQ31、vinyl、FFT），既拿到口碑，又不暴露音源部分。
这一步不急，等 DSP 稳定后再做。

## 五、什么时候执行

顺序（2026-12-12 进度）：
1. ✅ P6 清理批：诊断代码已删（自检/统计链）；性能以真机长跑验证为准
2. ✅ 许可证页已落地；⏳ 正式签名 + 防泄漏加固（并行批次）
3. 建 release 仓 + 发布工作流（待签名就绪）
4. 开发仓转 Private，README 指向 release 仓

发布说明口径提醒：平台能力如实写（JOOX 地区受限、番茄分享链接+换源、
QQ/汽水需登录、付费内容靠用户自己账号），已知限制见 `FEATURE-MATRIX.md` §四，
不要把 stub/近似项（HRTF、USB 非独占、头追测手机、串行淡入）写成完整能力。

## 六、防泄露硬化（2026-12-12 落地）

> 诚实边界：**客户端无法绝对保密**。混淆、字符串编码、防篡改自检
> 全部能被决心足够的人绕过（Frida hook 返回值、跟调用栈拿明文）。
> 这一整套的目标是**最大化破解成本**：让批量扒取脚本失效、让
> 重打包分发的低成本路径断掉。真正的保密线仍是第二节第 1 条：
> 客户端里不放秘密（用户凭据只存本机加密存储、私有密钥不进包）。

| 项 | 做法 | 状态 |
| --- | --- | --- |
| R8 混淆 + 资源收缩 | release `minify + shrinkResources`；keep 覆盖 QuickJS(dokar3)、Lyricon vendored、kotlinx 序列化、Hilt、Media3、JNI、AIDL/Parcelable、全域枚举（valueOf 按名反序列化）；release 删除 Log.v/d | 已开，真机回归见下 |
| 字符串编码 | 酷狗签名盐、构建期注入的网关 API key 以 hex 密文存，运行时 xorshift32 还原（Kotlin/C++/Gradle 三处同算法）；明文不出现在 dex 与源码 | 已落地 |
| 防篡改自检 | 启动校验签名指纹、调试器、TracerPid、Frida/Xposed maps 特征；确凿信号（签名不符/注入）时网络层摘凭据头降级，软信号只记日志，debug 构建永不降级，不崩不锁 | 已落地；指纹判定待正式 keystore 注入 |
| 日志脱敏 | 全仓 Log 审计：业务代码只有崩溃日志一处且已过 LogRedactor；补 URL userinfo、dfid/qrsig 等规则；不挂 HttpLoggingInterceptor | 已落地 |
| 明文密钥审计 | 无硬编码 key/secret/token；`SCRIPT_INFO_TOKEN` 是占位符非凭据；盐已编码（上） | 已扫 |
| 证书固定 | 只 pin 默认网关 host、平台域名永不 pin；pin 经 `GATEWAY_CERT_PINS` 注入且须 ≥2 个（主+备用）才启用；用户改 BASE_URL 到其它 host 即绕开，不锁死 | 机制就绪，**pin 值未注入 = 未启用** |
| 16KB 页大小 | 自有 .so 在 CMake 按 16KB 对齐（arm64/x86_64），`useLegacyPackaging=false`；CI 用 `zipalign -P 16` 报告 | 自有库已对齐；预编译 .so（QuickJS/Steam Audio）待 CI 报告确认 |
| 发布签名 | keystore 不入仓，CI secrets 注入（下）；无密钥时 debug 签名兜底 + 构建日志警告；正式版 `versionName = 0.0.0.1`（tag `v0.0.0.1`，定义在 `app/build.gradle.kts`，CI 不注入 `VERSION_NAME`）；`versionCode` 与之解耦、由 CI 以 `github.run_number` 注入单调递增、永不回退（覆盖更新靠它判定，绝不随 versionName 归零），可经 `VERSION_CODE/VERSION_NAME` 注入覆盖 | 正式 keystore 已配置在用，`REQUIRE_RELEASE_SIGNING=true` 已开（2026-12-30 核实） |

### 正式发布前要配的 GitHub Secrets

| Secret | 内容 |
| --- | --- |
| `KEYSTORE_BASE64` | 正式 keystore 文件的 base64（`base64 -w0 release.keystore`） |
| `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` | keystore 口令与别名 |
| `EXPECTED_CERT_SHA256` | 正式证书 SHA-256 指纹（逗号分隔可多值，轮换期新旧并存）。取法：`keytool -list -v -keystore release.keystore -alias <别名>` 看 SHA256 行 |
| `GATEWAY_CERT_PINS` | 网关 SPKI pin，逗号分隔 ≥2 个（主证书 + 备用/下一把钥匙）。取法：`openssl s_client -connect <网关host>:443 -servername <网关host> </dev/null 2>/dev/null \| openssl x509 -pubkey -noout \| openssl pkey -pubin -outform der \| openssl dgst -sha256 -binary \| openssl enc -base64`，结果加 `sha256/` 前缀 |

### 固定签名指纹（覆盖更新的前提，2026-12-12 根因与方案）

覆盖安装要求**包名相同 + 签名证书相同 + versionCode 不降**。
此前装不上是三条里两条没满足：compile 作业没恢复 debug keystore
缓存、每个 run 现生成一把钥匙（debug 指纹次次不同，与 release
兜底包也不同，实证同批两包指纹不一致）；`versionCode` 恒为 2。
已修：两作业共用同一缓存钥匙、CI 以 `github.run_number` 注入
单调递增的 `versionCode`、release 成品包过 apksigner 指纹门
（配了 `EXPECTED_CERT_SHA256` 不一致就 CI 红）。

但缓存钥匙只是过渡：GitHub Actions 缓存 7 天不用或超配额会被
淘汰，淘汰后自动换钥匙、指纹漂移。**真正固定指纹只能靠正式
keystore**，且必须由夜雨本人生成保管（私钥不进仓库、不进聊天、
不由 CI/助手生成——谁生成谁就能冒充签名）：

```bash
# 在自己电脑上执行（需 JDK 的 keytool），口令自己定、自己记
keytool -genkeypair -v -keystore release.keystore -alias yieyu \
  -keyalg RSA -keysize 4096 -validity 10000
# 看证书指纹（SHA256 行，冒号可留，校验时自动忽略）
keytool -list -v -keystore release.keystore -alias yieyu
# 转 base64 供填 Secret（Linux；macOS 去掉 -w0 并删换行）
base64 -w0 release.keystore
```

然后在 GitHub 仓库 Settings → Secrets and variables → Actions
填上表 5 个 Secret（PKCS12 格式下 `KEY_PASSWORD` 与
`KEYSTORE_PASSWORD` 填同一个），再把同页 Variables 里的
`REQUIRE_RELEASE_SIGNING` 设为 `true`——此后 secret 缺失或指纹
不符 CI 直接红，绝不静默换指纹出包。keystore 文件与口令离线
多处备份：**丢了就永远无法再给已装用户覆盖更新**，只能换包名
重发。指纹本身是公开信息，可随 APK 一起公布供校验。

现行状态（2026-12-30 核实）：正式签名 secrets 与
`EXPECTED_CERT_SHA256` 已配置、变量 `REQUIRE_RELEASE_SIGNING`
已为 `true`，release/drift 只在可信触发跑（fork PR 不碰正式
签名作业）；debug keystore 缓存恢复已全删（缓存 fork PR 可读
等于公开），debug 包指纹每次现生成、装前先卸载旧 debug 包。

切换注意：首个正式签名包与当前 debug 签名包指纹不同，
**必须先卸载旧版再装**（数据会清，先用 App 内备份/导出歌单），
此后每版同指纹 + versionCode 递增即可直接覆盖更新；正式发版的
`versionCode` 不得低于已分发 CI 包的最大值。

证书轮换纪律（pin 的命门）：**先发带新 pin 的版本，再换服务器证书**；
备用 pin 提前生成下一把钥匙并 pin 上，轮换时直接切。pin 全过期时
用户自救路径是设置里把 BASE_URL 改到其它 host——所以网关域名
最好预留一个备用域名。

### ABI 分包（2026-12-13 夜雨拍板）

universal 包里三套 native 库约占 27MB，单台设备只用得上一套，
正式包涨到约 40MB。分包口径（`app/build.gradle.kts` 的 `splits.abi`
+ `androidComponents` 写 versionCode，debug/release 同口径）：

| 包 | 产物名 | 估算体积（release） | versionCode |
| --- | --- | --- | --- |
| arm64-v8a | `app-arm64-v8a-release.apk` | 约 21MB | 基础码×10+2 |
| armeabi-v7a | `app-armeabi-v7a-release.apk` | 约 20MB | 基础码×10+1 |
| x86_64 | `app-x86_64-release.apk` | 约 21MB | 基础码×10+3 |
| universal 兜底 | `app-universal-release.apk` | 约 40MB | 基础码×10 |

体积是按上一 universal 包的 lib 构成拆算的**估算**，以 CI 实包为准。
基础码仍是 CI 的 `github.run_number`；偏移只占个位，下一批最小码
仍大于上一批最大码，同签名覆盖升级永不判降级；分包前已装的
universal 包（码 = 旧基础码）被新包覆盖也只升不降。

分发纪律：应用内更新检查按设备 `Build.SUPPORTED_ABIS` 顺序选包、
选不到回退 universal、绝不选错架构。认不出架构的分发渠道给
universal。GitHub Release 附件保留带架构的包名原样上传。

### 直出 APK（2026-12-13 夜雨拍板：资产列表没有 .zip）

两种“资产”分清：

| 资产 | 直出 .apk | 做法 |
| --- | --- | --- |
| Actions artifact | ✅ | `upload-artifact@v7` 的 `archive: false` 单文件直出（v4 没有此能力，下载天生 zip）；artifact 名即 `app-<架构>-<debug\|release>.apk`，资产列表里直接下包 |
| Release assets | ✅ | 滚动 prerelease `ci-latest` 直挂 4 个 release APK，附件列表直接是 .apk |

下载位置：仓库 **Releases →「CI 最新包（非正式版）」**附件里四个
.apk 按架构选；或 Actions 某次 run 的 Artifacts 列表，debug/release
八个 .apk 直接下。两处都不用解 zip。mapping.txt 仍只在私有
artifact（zip），绝不进 Release 附件。

安全口径：`ci-latest` 是 prerelease，不进 `releases/latest`，
应用内更新检查不会把 CI 包误判成正式升级；不升 versionName、
标题明写非正式版，正式版仍遵循 1000-CI-Pass 走 `v*` tag。
每次 push main 先删旧 `ci-latest`（含标签）再重建，附件永远只有
最新四包、不堆旧包；`contents` 写权限只给发布 job，PR/tag 不触发。

### 形式化验证门禁（2026-12-13 夜雨拍板：正式版出包前必过，测试版不跑）

形式化太慢，微调不跑。只有正式版（tag `v*` 推送）`android.yml`
的 `formal` job 才以可复用工作流调用 `formal.yml`
（TLA+ 音频焦点穷举 / Kani 十一 harness / CBMC 标量内核），
`release` job `needs: [compile, formal]`：三条不全绿正式包
出不来。测试版（main 推送 CI 包）formal skipped，release 靠
`always()` + result 表达式照常出包，`publish-ci-apk` 仅 main
推送不变。形式化独立触发保留手动 + 每夜；证明不进 APK。
详见 `formal/README.md`。

### 真机验证点（release 包）

1. 冷启动、播放、搜索、登录、歌词推送（Lyricon）、自定义源脚本、
   小组件、桌面歌词——R8 keep 漏项通常表现为这几处运行时崩溃。
2. 酷狗登录后高音质出链与歌单导入（盐还原正确性，服务端签名校验）。
3. logcat 看 `yieyu-security` 自检日志：正常包应 `compromised=false`。
4. 16KB 页设备（或模拟器 16KB 镜像）能安装启动；CI zipalign 报告无未对齐 .so。
