> **历史文档定位（2026-12-12）**：本文件是 P0 时代起的手工逐轮改动清单，
> 只用于追溯早期轮次，不再更新。近期变更看 `CHANGELOG.md` 手写摘要与 git log；
> 平台/功能现状以 `FEATURE-MATRIX.md` 与代码为准，本文旧结论（如平台不可播、
> 功能待做）多已被后续批次取代，不要照本文判断现状。

# P0 改动清单（2026-11-29）

目标只有一个：**让 CI 第一次 run 就能出包，并且失败时一次看全所有错误。**

## 怎么用

- **整包替换**：把 `yieyu-music-app.zip` 解压出的目录内容覆盖到你的仓库根目录（保留 `.git`），然后 commit。
- **有 git 的地方**：`git apply -p1 p0.patch`（补丁里的路径前缀是 `yieyu-backup-0053/` 与 `yieyu-music-app-main/`）。
- **只想手工改**：一共 14 个文件，下面表格给了每个文件的改动要点；其中真正影响编译的只有前 5 项。

## 改动清单

| # | 文件 | 改了什么 | 为什么（不这么改会怎样） |
|---|---|---|---|
| 1 | `gradle/libs.versions.toml` | 新增 `androidx-compose-foundation`、`androidx-compose-animation` 两个 catalog 条目 | 代码直接调 `Canvas`/`LazyColumn`/`AnimatedVisibility`，之前靠 material3 的传递依赖；某次依赖升级就会「突然找不到符号」 |
| 2 | `core/ui/build.gradle.kts` | `api` 显式声明 foundation + animation | 同上（本模块是它们的主要使用者） |
| 3 | `feature/player/build.gradle.kts`、`feature/search/build.gradle.kts` | 显式声明 foundation（player 另加 animation） | 同上 |
| 4 | `app/build.gradle.kts` | 显式声明 `lifecycle-viewmodel-ktx`、foundation | `SettingsViewModel` 用 `viewModelScope`，之前是传递依赖 |
| 5 | `core/network/.../remote/RemoteApiProvider.kt` | 新增 `fun interface RemoteApiFactory`，`RemoteApiProvider` 实现它 | 让「取 Retrofit」可替换 → 可单测；也给下面第 6 项铺路 |
| 6 | `core/network/.../remote/RemoteMusicApiService.kt` | 改为注入 `RemoteApiFactory`，每次调用前取实例 | **原来 Retrofit 是 `@Singleton`，设置页改 baseUrl 根本不生效**——你接 BFF 时一定踩这个 |
| 7 | `core/network/.../di/NetworkModule.kt` | 删掉 `@Provides RemoteApiService`，新增 `@Binds RemoteApiProvider -> RemoteApiFactory` | 同第 6 项 |
| 8 | `core/network/.../remote/RemoteMusicApiServiceTest.kt` | 用 `RemoteApiFactory { fakeApi }` 构造 | 跟随构造签名变化（否则单测编译不过） |
| 9 | `.github/actions/setup/action.yml`（新） | composite action：JDK17 + Gradle 8.11.1 + SDK35/NDK/CMake + 生成 wrapper | 两个 job 共用一份环境定义，避免「一个装了 NDK 另一个没装」 |
| 10 | `.github/workflows/android.yml` | 重写成 `apk` + `test` 两个并行 job；`--continue`；artifact 始终上传；CI **不再注入 API Key** | 出包不被单测连坐；错误一次看全；key 不再被编进 APK |
| 11 | `README.md` | 修正三处与代码不符的描述（没有平台直连 / R8 未开 / 选择器没禁用），补上 BFF 契约表 | 文档领先代码会直接误导下一次改动 |
| 12 | `STATUS.md` | 加 P0 记录与被核实的 API 结论；删掉不存在的 `MockMusicApiService`；重排下一步 | 交接单必须能信 |
| 13 | `BUILD.md` | 新增「首轮失败定位」表 + CI 结构图；修正「选择器里禁用」等陈述 | 你只有 CI 一个编译手段，排错表比什么都值钱 |
| 14 | `PLAN.md`（新） | P0~P5 路线 + BFF 契约 + `Song.source` 的必要性 + 不做清单 | 把「为什么这么排」固化下来 |

## 没有改动（但你应该知道）

- `Media3 1.4.1` 的 API 我逐个核对过了（下载真实 sources jar）：`setAudioProcessorChain(AudioProcessorChain)`、
  `DefaultAudioProcessorChain(vararg AudioProcessor)`、`buildAudioSink(Context, Boolean, Boolean)`、
  `BaseAudioProcessor.getOutput()/replaceOutputBuffer` 用法全部正确。
  **特别更正**：`DefaultAudioProcessorChain(processor)` 内部会自动补 `SonicAudioProcessor` 与
  `SilenceSkippingAudioProcessor`，所以你的倍速能力**不会**因为这个写法丢失。
- `setEnableFloatOutput(false)` 仍然保留（它让抽头确定拿到 PCM16）；代价是 24bit/无损会被降到 16bit，
  这条记进 PLAN 的 P2，等要卖 hi-res 时再改。
- `preflight.sh` 的「括号平衡」检查会把字符串里的 `{}` 也算进去，属于弱检查；`check_impl.sh` 是好东西，保留。

## 首次 CI 你会看到什么

1. `apk` job：preflight → 环境安装（第一次 3~5 分钟）→ 编译（第一次 8~15 分钟）→ 上传 `yieyu-apk`
2. `test` job：同一个环境 → `./gradlew test --continue` → 上传 `yieyu-test-report`
3. 若失败：日志里搜 `e: file://` （Kotlin 编译错误）或 `FAILURE:`；同时会有 `yieyu-build-reports` artifact

---

# 第 2 轮：平台选择器重做（按你给的参考图）

## 改了什么

| 文件 | 改动 |
|---|---|
| `feature/search/.../SourceDialog.kt` | **删除**（原来的居中 Dialog 没了） |
| `feature/search/.../PlatformSelector.kt` | **新增**：`PlatformRow`（左上当前平台 + 右上「更换」，都可点）、`PlatformScrim`（点空白处收起）、`PlatformMenu`（白底圆角卡片，当前项高亮，无分隔线，宽度 min 176dp） |
| `feature/search/.../SearchScreen.kt` | 去掉「切换平台」TextButton；根布局改成 `Box`，下拉卡片作为**叠层**盖在内容上（不是把列表往下挤）；卡片 y 坐标用 `onGloballyPositioned` 实测「平台行底边」再换算 dp，字体/间距变了也不会错位 |
| `feature/search/.../SearchViewModel.kt` | 换源后自动用当前关键词**重搜**（之前只弹一句「已切换」，列表还是旧的） |
| `core/network/.../RemoteMusicApiService.kt` | baseUrl 还是占位地址且用户没在设置页填过时，直接返回「还没配置音源 API：到设置页填 BASE_URL」，而不是让用户看到 `HTTP 404` |
| `core/network/.../RemoteMusicApiServiceTest.kt` | 跟随构造参数变化补一个假的 `RemoteApiSettings` |

## 交互细节

- 「网易云音乐」和「更换」都能点；展开后右侧文字变成「收起」
- 点卡片外的任意空白 = 收起；点某一项 = 切换 + 立刻重搜 + Toast 提示
- 列表顺序就是 `MusicPlatform` 的枚举顺序：网易云 → QQ → 酷狗 → 酷我 → JOOX → 番茄听书 → 汽水 → 哔哩哔哩
- 卡片不带分隔线、当前项用主色 + SemiBold，其余用 `onSurface`

---

# 第 3 轮：服务端就绪（`server/bff.js`）

你说「客户端保证能搜到歌就行，不需要在客户端里加接口」——所以这次一行平台代码都没往客户端加，
而是把平台差异全部放进了一个单文件服务端。

| 文件 | 说明 |
|---|---|
| `server/bff.js`（新） | 349 行，**零第三方依赖**（只用 Node 内置 `http/https`），四个接口 + `/healthz` |
| `server/README.md`（新） | 三种部署方式（电脑同 WiFi / VPS / 手机 Termux）、App 里怎么填 BASE_URL、可选鉴权、systemd、常见问题 |

## 本机实测（都是真跑的，不是猜）

| 接口 | 结果 |
|---|---|
| `/search?keyword=夜航星&pageSize=2` | 200，301 条命中，`id/name/artists/album/cover/durationMs` 齐全，533ms |
| `/url?id=1431292823&quality=exhigh` | 200，`https://m10.music.126.net/…mp3`，**直链实测 206 audio/mpeg** |
| `/url?...&quality=lossless` | 匿名拿不到无损：上游把 999000 悄悄降成 320k → 服务端按**实际 br** 回报 `exhigh` |
| `/lyric?id=1431292823` | 200，1413 字符 LRC |
| `/suggest?keyword=夜航` | 200，6 条联想 |
| `source=qq` | 200 + `{code:404, message:"这个音源还没接：qq（当前支持 netease）"}`，绝不假装支持 |
| 设 `API_KEY` 后不带 key | 401 + 明确提示；带 `x-api-key` 或 `?key=` 正常 |

## 关键实现点（踩过的坑都处理了）

1. **封面**：搜索接口只给 `picId`，封面要再发一次批量 `/api/song/detail?ids=[…]`（一页一次请求，不是每首一次）
2. **损耗档**：匿名请求 `br=999000/1900000` 上游会返回 320k 且 `code=200`——必须**按实际返回的 br 回报**，
   否则 UI 会显示"无损"但实际是 320k
3. **http→https**：网易直链是 `http://`，统一改写成 `https://`（实测同样 206），避免明文限制
4. **Referer/UA**：取流时带桌面 UA + `Referer: https://music.163.com/`；返回给客户端的
   `headers` 里也带 Referer，播放器会自动加上防 403
5. **不发送 `Accept-Encoding: gzip`**：避免还要处理解压，直连就是明文 JSON
6. **进程内缓存**：搜索 5 分钟 / 直链 10 分钟 / 歌词 1 天 / 联想 10 分钟，上限 500 条 LRU 式清理
7. **错误一律返回 JSON**（HTTP 仍是 200，用 `code` 区分）：客户端逻辑简单，不会遇到"非 JSON"崩溃

---

# 第 4 轮：直连 LX-Source 网关（替换掉 BFF 客户端）

前提变了：你的网关就在本机 **127.0.0.1:1101（LX-Source 1.1.17）**，我不再需要自建 BFF。
这一轮把老项目（`Yieyu-music-lxsp`）的「API + key」层按**真实网关实测结果**重写进新项目。

## 对网关的实测（不是猜的）

| 探测 | 结果 |
|---|---|
| `GET /api/v0/` | `200`，`{"version":"1.1.17","source":{"wy":[...],"kg":null,...},"auth":{"apikey":true}}`——**不需要密钥** |
| `GET /api/v0/url/wy/…/320k`（无密钥 / 错密钥） | `403` + `{"code":403,"msg":"密钥验证失败","data":null}` |
| `GET /api/v0/manifest` | `404`——所以这不是 LXSP v2，是**旧版 lx-source 家族** |
| 网关自带 `/doc/` | 明确写：`key` 走 `X-Request-Key` 头，`?key=` 只是「无法设置请求头」时的兜底 |
| 网关 WebUI `search/search.js` | 搜索走 `/api/v1/search/{pt}/{t}/{q}`，分页 `pg`/`sz`，**请求头就是 `X-Request-Key`** |

## 找到并修掉的老项目 bug

| # | bug | 症状 | 修法 |
| --- | --- | --- | --- |
| 1 | 文档/部分代码用 `X-Api-Key`，网关实际认 **`X-Request-Key`** | 照文档实现 → 永远 `403 密钥验证失败` | 默认发 `X-Request-Key`，头名可在设置页改；`?key=` 只作兜底开关 |
| 2 | lx-source 适配层的 `search()` **直接 throw unsupported**（旧项目靠本地 JS 源搜索兜着） | 新项目没有 JS 引擎 → **搜不到歌** | 补上网关 v1 搜索 `/api/v1/search?pt=&t=so&q=&pg=&sz=`，含路径形式兜底 |
| 3 | 探测逻辑把 `403` 当成「这不是该网关」 | 用户只看到「没有可用音源」，看不到「密钥错」 | `LxError(403)` 一路抛到 UI，文案用网关的 `msg` |
| 4 | 把「错误占位音频」当直链（`data=/api/v1/file/er/error.mp3`） | 点了不出声 / 一秒就停，且不换源 | 命中 `/er{1,2}or\.mp3` 一律判失败 |
| 5 | `ext.expi` 是**秒**，原样当 `expiresAt` | 下游按毫秒比较 → 立刻判过期、反复重解析 | `×1000` |
| 6 | `code` 缺失被当成功 | 空响应误判成功 | 只有 `0`/`200` 算成功 |
| 7 | 地址要用户自己保证尾斜杠、且不能带 `/api/v0` | 少一个 `/` 就 404 | `normalizeBase()` 归一（补 `http://`、去尾斜杠、去重复前缀） |

## 新增/改动文件

| 文件 | 说明 |
|---|---|
| `core/network/.../lxs/LxProtocol.kt`（新） | 协议常量、地址归一、音质词汇与降档链、占位音频判定、平台→`pt` 映射 |
| `core/network/.../lxs/LxSourceClient.kt`（新） | HTTP 实现：源清单（5 分钟缓存）、搜索、取流（降档链）、歌词、封面、`verifyKey()` |
| `core/network/.../lxs/LxSourceMusicApiService.kt`（新） | 适配成 `MusicApiService`，把网关错误翻成实体 code/message |
| `core/network/.../remote/*`（删） | 旧的 BFF/Retrofit 客户端 |
| `core/network/.../RemoteApiSettingsImpl.kt` | 默认 `http://127.0.0.1:1101`、默认头 `X-Request-Key`、**不再补尾斜杠** |
| `core/network/build.gradle.kts` | 同上默认值 |
| `app/.../SettingsViewModel.kt`、`SettingsScreen.kt` | 新增「测试连接」（先 `/api/v0/` 验地址、再打取流验密钥）；提示 4 秒后自动消失（以前是立刻 consume，等于闪一下） |
| `core/network/src/test/.../lxs/LxSourceMusicApiServiceTest.kt`（新） | 6 个用例，覆盖上面 #3/#4/#5 与字段映射 |
| `server/`（删） | 客户端直连网关后，BFF 成了多余一层 |

## 设置页怎么填

- **BASE_URL**：`127.0.0.1:1101`（**不用结尾斜杠**，客户端自动补 `http://`）
- **API_KEY**：你网关的接口密钥
- 点「**测试连接**」→ 会显示 `✓ 网关 1.1.17 · 音源 wy/kw/tx/mg · 密钥有效` 或明确的失败原因


---

# 第 5 轮：首次 CI 全绿

| 提交 | 内容 | CI |
| --- | --- | --- |
| `815b487` | 第 1~4 轮的全部改动（8 新增 / 16 修改 / 6 删除） | ❌ `feature/search` 一处编译错误 |
| `b33877e` | 修 `PlatformSelector.kt`：`positionInParent()` → `localPositionOf()` | ✅ run #300 全绿 |

失败原因只有一个（第一次真编译就暴露了）：

```
e: PlatformSelector.kt:46:39 Unresolved reference 'positionInParent'.
```

`LayoutCoordinates.positionInParent()` 在 Compose UI 1.7 里已经不存在（只剩 `localToRoot/localToWindow/localPositionOf`）。
修法：`PlatformRow` 把自己的 `LayoutCoordinates` 交给 `SearchScreen`，用
`box.localPositionOf(row, Offset.Zero).y + row.size.height` 在**本屏 Box 的坐标系**里算偏移——
既不用 `positionInParent`，也不钉死 dp。

```
run #300:  apk ✅ 127s（artifact yieyu-apk 21.7MB）   test ✅ 131s（49 项单测全过）
```


---

# 第 6 轮：纠正分工 —— 搜索在客户端，API 只负责解析

## 你报的现象

设置页填 `https://c.wwwweb.top` + key，「测试连接」显示 ✓（那是更早一次对 `127.0.0.1:1101` 的结果），
但一搜索就是红字 **「接口不存在」**。

## 我实测出的原因

| 探测 | 结果 |
| --- | --- |
| `GET https://c.wwwweb.top/api/v0/` | **404** `{"code":404,"message":"接口不存在"}` |
| `POST https://c.wwwweb.top/app/getUrl` | **200** `{"code":200,"url":"http://m8.music.126.net/….mp3","ekey":"","quality":"320k","_cacheTTL":540}` |
| `POST /app/checkAuth` | `{"valid":false,"message":"卡密不存在"}`（但 getUrl 照样能用，key 没被强校验） |
| 五档音质 | 128k / 320k / flac / flac24bit(回报 hires) / master **全部 200** |
| 直链 Range | `206 audio/mpeg` ✅ |

结论：`c.wwwweb.top` 是 **IKUN 解析服务**，只有 `/app/getUrl`，没有 `/api/v1/search`，也没有 `/api/v0/*`。
我上一版把搜索也挂在服务端上，所以必然「接口不存在」。

## 改成什么

| 层 | 谁做 | 实现 |
| --- | --- | --- |
| 搜索 / 联想 / 歌词 / 封面 | **客户端** | `source/NeteaseApi.kt`（`music.163.com` 公开接口，无需密钥） |
| id → 直链 | **解析服务** | `source/ResolveClient.kt`：自动识别 IKUN `POST /app/getUrl` 或 LX-Source `GET /api/v0/url` |
| 装配 | — | `source/MusicApiServiceImpl.kt` |
| 平台能力 | 领域层 | `MusicPlatform.searchable`（只有网易云 true） |

UI 也跟着改：
- 平台列表里没有搜索源的平台**灰掉**并标「搜索未接入（仅解析）」，点了会 Toast 说明（不会再让你选完才发现搜不到）
- 设置页文案改成「解析服务」，BASE_URL 示例改为 `c.wwwweb.top`
- 「测试连接」现在分别验两件事：**解析服务**（真拿一首歌试解析）+ **客户端搜索**（打个真实搜索请求）

## 顺手保住的坑（都写进单测了）

- 占位音频 `…/er/error.mp3` 必须判失败（否则「点了不出声」）
- `code` 缺失不算成功
- `ext.expi` 是秒 → 毫秒
- `flac24bit` 会被服务端说成 `hires`，必须认出来
- 地址归一：`c.wwwweb.top` / `https://c.wwwweb.top/` / `127.0.0.1:1101` / 带 `/api/v0` 都能用，**用户不用填斜杠**


---

# 第 7 轮：CI 两次红 → 全绿（run #302）

## 第一次红（#301 · `364c319`）

```
e: ResolveClient.kt:107:30  Unresolved reference 'downgradeLadder'.
e: ResolveClient.kt:162:30  Unresolved reference 'downgradeLadder'.
e: ResolveClient.kt:107:30  Method 'iterator()' is ambiguous for this expression.
```

原因：我把 `val AudioQuality.downgradeLadder` 写在了 `object SourceProtocol { … }` **内部**。
那是「成员扩展」，只有 SourceProtocol 自己的作用域看得见，`ResolveClient` 里当然找不到。

修法：两个音质扩展属性（`qualityWord` / `downgradeLadder`）移到**文件级**，并在注释里写明原因。

> 这是第二次踩同一个坑了（上一轮是 `positionInParent`，性质不同但都是「以为能用其实不在作用域」）。
> 所以给推送前预检加了第 5 条规则：扫 `val Type.xxx` / `fun Type.xxx()` 这种**缩进在 class/object 内**的声明并告警。

## 第二次绿（#302 · `fd465b94`）

```
apk  ✅ 164s → artifact yieyu-apk 21.7MB
test ✅  93s → 58 项单测全过
     domain 13 / network 26（含 source.SourceMapperTest 9）/ player 9 / search 16
```

`SourceMapperTest` 覆盖的正是这次重构最容易默默错的地方：

| 用例 | 防的是什么 |
| --- | --- |
| `parseSearch_mapsNeteaseSong` | 网易云字段（`artists[].name` / `album.picUrl` / `duration`）映射错 |
| `parseCovers_readsAlbumPicUrl` | 批量补封面拿不到 picUrl |
| `parseSuggest_dedupesAndLimitsToEight` | 联想去重/截断 |
| `qualityWords_roundTrip` | `flac24bit` 被服务端说成 `hires` 时认不出来 |
| `downgradeLadder_endsAt128k` | 降档链尾部不是 128k |
| `normalizeBase_acceptsAllTheFormsUserMayPaste` | 用户粘 `c.wwwweb.top`（无协议）/带尾斜杠/带 `/api/v0` |
| `errorPlaceholder_isRejected` | 把 `…/er/error.mp3` 当歌播（「点了不出声」） |
| `platformMapping_coversBothBackends` | IKUN 用 `wyy`、LX-Source 用 `wy`，别混 |


---

# 第 8 轮：C/C++ 接上（实时安全 + 译文歌词 + 模拟器验证）

## 修掉的真问题

| # | 问题 | 现在 |
| --- | --- | --- |
| 1 | FFT 每次调用 `new` 两个 `std::vector` —— 音频线程上 malloc | `thread_local` 复用，稳态零分配 |
| 2 | `g_pcm` / `bins` / 歌词结果都是**全局单例**，多线程并发会串数据 | 全部 `thread_local` |
| 3 | `fft_size` 没校验 2 的幂（radix-2 前提） | 收成 [64, 8192] 内的 2 的幂 |
| 4 | 增益 > 1 用硬钳位，波形被削成方波（刺耳失真） | 新增软限幅：0.8 满量程内线性，超出按 tanh 压缩 |
| 5 | LRC 的 `[offset:±ms]` 被忽略 | 解析偏移并应用到整首 |
| 6 | 网易云的 `tlyric`（译文）从来没被用过 | 客户端取两份，C 解析器分别解析，领域层按时间对齐合并 |
| 7 | 7 个 JNI 测试从没在 CI 跑过 | 新增 `native` job，x86_64 模拟器跑 13 个测试 |

## 新功能（看得见的）

- **歌词双语**：正文下面小字显示译文（逐行对齐，容差 60ms；译文与原文相同就不重复显示）
- **设置页「C/C++ 引擎」一行**：`ok · yieyu-audio-engine/1.1 · fft=32 bin · 峰值bin=1`
  ——启动自检的结果，能直接看出 so 加载、FFT、限幅是否正常

## 新增测试

| 层 | 用例 | 防的是 |
| --- | --- | --- |
| 领域（JVM，5 个） | `LyricTranslationTest` | 译文按时间对齐/容差/空译文/同文不重复 |
| JNI（模拟器，+6 个） | `lrc_parsesTimesAndText`、`lrc_appliesOffsetTag`、`lrc_handlesMultipleTimestampsOnOneLine`、`gainSoft_doesNotClipToSquareWave`、`spectrum_isDeterministic`、`spectrum_survivesConcurrentCallsFromTwoThreads` | offset、多标签、软限幅不削顶、确定性、线程隔离 |


---

# 第 9 轮：三 job 全绿（run #304）· C/C++ 真的接了

| job | 结果 |
| --- | --- |
| `apk` | ✅ 116s → `yieyu-apk` 21.7MB |
| `test` | ✅ 96s → **63 项单测**（domain 18 / network 20 / player 9 / search 16） |
| `native` | ✅ 180s → **14 个 JNI 仪器测试** 全部通过（so 加载 / FFT 峰值 / 静音 / 硬限幅 / 软限幅 / 饱和不回绕 / 频谱确定性 / 双线程并发 / LRC 时间 / LRC offset / 多标签 / 实时性 <2ms） |

中途 #303 挂了两处，都是**测试期望写错**，不是产品逻辑错：

1. `LyricTranslationTest.keepsOriginalWhenTranslationIsEmpty` 第二句写成了
   `Lyric.EMPTY.withTranslation(x) == main`（正文为空时不可能等于有内容的 main）；
   应该是 `== Lyric.EMPTY`（原文为空就不造行）。
2. `gainSoft_doesNotClipToSquareWave` 用 `30000 × 2.0` 驱动 —— 1.83 倍满量程，
   **任何**限幅器都会饱和到 32767，断言「应 < 32767」当然失败。
   改成 1.2 倍（软限幅 ≈32289 < 硬限幅 32767），并补了一条「极限驱动要饱和但不回绕」。

顺便证明了一件事：**JNI 测试现在真的在跑**。之前那些 native 测试只存在于文档里，
从没被任何 CI 执行过；现在 `native` job 会在 x86_64 模拟器上真机式跑一遍，
报告在 artifact `yieyu-native-test-report` 里。


---

# 第 10 轮：P2 播放链路 + 热更新 + R8 + 死代码清理

## 1) P2 播放链路

| 问题（改之前） | 现在 |
| --- | --- |
| `ResolvingDataSource` 里 `runBlocking` 解析地址：阻塞 Loader 线程、切歌/seek 卡住、真实错误被吞成 `IOException` | DataSource **只查内存缓存**（O(1)），未命中抛 `UrlNotReadyException` → 异步解析 → `prepare()` 重试 |
| 直链缓存无上限、无过期 | `UrlResolver`：LRU 64 + TTL（取 `_cacheTTL`/`expi`，**上限 5 分钟**）+ single-flight（同曲并发只打一次网络） |
| 播放失败就弹错误，不换源不降档 | 清缓存 → 逐档降音质（只影响这一首，不动用户全局设置）→ 跳过（单曲循环/单曲队列不跳） |
| 切歌才去解析，必然等一次网络 | 播放中预取**下两首** |
| 频谱 20fps 塞在 `PlayerUiState` → 播放页整页 20fps 重组 | 频谱独立 `StateFlow`，只有 `SpectrumBars` 订阅 |

## 2) 热更新（**只热更配置，不热更代码**）

- 新增 `remote/config.json`：`version / baseUrl / apiKey / searchEnabled / note / minQuality`
- `RemoteConfigRepository`：启动后台拉一次 + 设置页手动「检查更新」；
  只接受已知字段、https、≤64KB，校验失败就继续用上次成功的（再不行用内置默认）
- 生效点：`ResolveClient` 的地址与密钥、`MusicApiServiceImpl` 的搜索开关、设置页公告卡片
- 明确不做：Tinker/Thinker 式代码热修 —— 风险、体积、合规都不是这个项目该背的

## 3) R8 混淆加回来

- `release`：`isMinifyEnabled = true` + `isShrinkResources = true`
- `proguard-rules.pro`：`@Serializable`（Companion/serializer）、JNI（`native <methods>`）、
  枚举 `valueOf/values`、崩溃页、第三方 `-dontwarn`
- CI：**每次推送都编译 release**（R8 漏 keep 一般是运行时崩，等打 tag 才发现就晚了）

## 4) 死代码清理

| 删掉 | 原因 |
| --- | --- |
| `supportsBlur`（core/ui/Glass.kt） | 全仓库 0 引用 |
| `ExtraRow`（feature/player/PlayerExtras.kt） | 播放页自己实现了工具行，这个从没被调用 |
| 24 条未使用 import（13 个文件） | 顺带清理 |

> 清理脚本差点把 `getValue`/`setValue` 一起删掉（`by` 委托在正文里不出现这两个名字），
> 已恢复 9 个文件，并给预检加了规则 6 防再犯。


---

# 第 11 轮：run #308 三 job 全绿（R8 生效）

```
apk    ✅ 203s → artifact 28.6MB（debug 25.2MB + release 6.3MB + mapping.txt 43MB）
test   ✅  98s → 63 项单测
native ✅ 369s → 14 个 JNI 仪器测试
```

**R8 确实生效了**：release APK **6.3MB**（debug 是 25MB），mapping.txt 43MB 说明混淆在跑。

这一轮为了绿，踩了 4 次（全部是我的问题，不是设计问题）：

| run | 错误 | 修复 |
| --- | --- | --- |
| #305 | `progressTicker()` 漏写 `suspend` | 补上 |
| #306 | `PlayerReducerTest` 还引用已删除的 `SpectrumUpdated` / `spectrum` | 改成反射断言「UiState 里不该再有 spectrum」——把契约钉死 |
| #307 | proguard 里 `<1>();` 非法（R8: Unexpected character '<'） | 换成官方的 `public static <1> INSTANCE;` + `serializer(...)` |
| #308 | —— | ✅ |

## 这次真正交付的东西

1. **P2 播放链路**：`UrlResolver`（LRU64 + TTL≤5min + single-flight + 预取）、
   DataSource 不再联网（去掉 `runBlocking`）、失败逐档降音质再跳过、频谱移出 UiState
2. **热更新（配置级）**：`remote/config.json` + `RemoteConfigRepository`，
   可远程改解析服务地址 / 搜索开关 / 公告 / 最低音质；设置页有「检查更新」
3. **R8**：release 6.3MB，规则覆盖 `@Serializable`/JNI/枚举；CI 每次推送都编 release
4. **清理**：删 `supportsBlur`、`ExtraRow`、24 条未使用 import（并修回误删的 `getValue`/`setValue`）

---

# 第 12 轮：对照坤音（ikunshare/kunyin）修「放不了歌」

## 一、先做的事实核对（本机 curl 实测，2026-11-29）

| 实测项 | 结果 |
| --- | --- |
| `POST https://c.wwwweb.top/app/getUrl`，`wyy` + 空 `authst` | `code:200`，真链，`ekey:""` |
| 网易云五档 `128k/320k/flac/flac24bit/master` | 全部 200，全部真链 |
| 同一 URL 换 https + 只发 Range | `206 audio/mpeg`，**不需要 UA/Referer** |
| 客户端搜索 `music.163.com/api/search/get` | `200`，有结果 |
| `platform=qq` / `kugou` + 任意 `authst` | `403 卡密验证失败: 卡密不存在` |

结论：**网易云的取链链路本身是通的**，所以「放不了歌」在 App 自己的三个闸门上。

## 二、和坤音逐项对比后改掉的东西

| # | 闸门 | 坤音的做法 | 改前 | 改后 |
| --- | --- | --- | --- | --- |
| 1 | `ekey` | `DecryptingMediaDataSource` 分块下载 + `MflacCrypto` 解密 | 识别到 ekey 直接 `return 422`「暂时放不了」 | 先往**低档找明文**那一档；全是加密才交出去让播放器试播，失败文案说清原因 |
| 2 | 凭据 | `AuthManager` 管**卡密**，`/app/checkAuth` 校验 | 把「网关密钥」当 `authst` 发，QQ/酷狗/酷我 必 403 | 设置页拆 `API_KEY`（网关密钥）与 `AUTHST`（卡密）两格 + 「验证卡密」按钮 |
| 3 | 平台基因 | `MusicItem` 抽象基类 + 平台子类，`extractMusicId` 按平台取 mid/hash | `Song` 没有平台字段，用全局 `settings.platform()` | `Song.source`，取链走 `song.source`；`PlaybackCodec` 同步持久化（6 字段老数据兼容） |
| 4 | musicId | `qq→mid`、`kugou→hash.lowercase()`、其余→id | 一律发 `song.id` | `MusicPlatform.normalizeMusicId()`：酷狗转小写，QQ songmid 保持大小写 |
| 5 | 默认地址 | 写死云端解析服务 | `http://127.0.0.1:1101`（手机上没这个服务） | `https://c.wwwweb.top` |

## 三、照搬的设置项（只搬关掉会明显不对的）

新增「播放设置」组，改完即时生效不用点应用：

- 播放失败自动跳过（`autoSkipOnError`，默认开；单曲循环 / 队列只有一首时不跳）
- 其他应用播放时暂停（`audioFocus`：`PAUSE` / `NONE`=共同播放）
- 启动后自动播放（`autoPlayOnStart`，默认关 —— 冷启动只恢复队列不出声）

新增「缓存」组：

- 播放链接缓存条数显示 + 一键清空（`UrlResolver.clearAll()`）

> 没搬的：压低音量（要自己接管焦点淡入淡出，做不好是音量抽搐）、桌面歌词、歌词推送、
> 备份恢复、多平台同步 —— 都记在 P1/P2，不假装支持。

## 四、顺手修的

- `SourceProtocol.hasEkey()`：服务端没加密时也会回 `ekey`，形态是空串或字符串 `"null"`；
  只判断非 null 会把正常网易云误判成加密曲
- `RemoteApiSettingsImpl.reset()`：以前 `prefs.edit().clear()` 会把用户卡密一起删掉，改成只清网关配置
- `checkAuthst()`：设置页能当场验证卡密，不用等播放时撞 403

## 五、新增测试（把上面结论钉住）

| 用例 | 锁定的行为 |
| --- | --- |
| `hasEkey_treatsBlankAndLiteralNullAsNoEncryption` | `""` / `"null"` / `"NULL"` 都不算加密 |
| `normalizeMusicId_matchesWhatEachPlatformExpects` | 酷狗小写、QQ songmid 不动大小写 |
| `requiresAuthst_matchesServerBehaviour` | QQ/酷狗/酷我要卡密，网易云不要 |
| `roundTrip_keepsSource` | 平台基因过一遍磁盘还在 |
| `decode_legacySixFieldRecord_defaultsToNetease` | 老 6 字段队列不丢 |
| `search_tagsEverySongWithSearchPlatform` | 搜索结果打上搜索时的平台 |

## 六、补一件「不用猜」的事：三层自检

改了 `ResolveClient.probeStream()`：真去拉直链前 1KB，验 200/206 + 有数据 + Content-Type。

设置页「三层自检」现在按顺序报三段：

```
» ✓ 搜索（拿到样本 id=1431292823） · ✓ 取链（exhigh） · ✓ 直链可播（206 · audio/mpeg · 1024B）
```

以前只测「解析服务活没活」，**「取到地址但播不出声」这种情况完全看不出来**——
而那恰好是最像「放不了歌」的现象。现在断在哪一层会直接写在屏幕上。

## 七、本机链路复刻（node 脚本，非 App 内）

用同款 payload / 降档阶梯 / 占位判定 / ekey 判定 / https 升级跑了一遍真服务：

```
✓ 搜索: 3 首，取第一首「夜航星」id=1431292823
✓ quality=320k: code=200 实际=320k ttl=540s ekey=空(明文)
✓ HTTP: status=206 type=audio/mpeg bytes=4096 magic=MP3(ID3)
⇒ 整条网络链路自洽；App 放不了歌的原因在 App 内部（播放器 / 数据源 / R8 / JNI）
```

## 八、关键发现：手机上装的那版**根本不是修过的代码**

反编译手机上已装的 `com.yieyu.musicplayer`（6.4MB，2026-11-29 09:52 安装），
在 `classes.dex` 里按字符串比对：

| 标记 | 是否命中 | 说明 |
| --- | --- | --- |
| `暂时放不了` | **命中** | 老版 ekey 硬拒绝还在 |
| `127.0.0.1:1101` | **命中** | 老版默认地址还在 |
| `三层自检` / `取链需要卡密` / `验证卡密` / `播放失败自动跳过` | 未命中 | 今天所有修复都没进这版 |
| `搜索未接入` / `仅解析` | 命中 | 说明它来自第 6 轮之后的源码 |

也就是说：**用户从来没跑过一次带修复的包**，「放不了歌」是旧代码的表现。

## 九、顺手量化了老代码的 ekey 闸门会不会误杀网易云

老判定是 `encrypted = !ekey.isNullOrBlank()`，而 `str()` 会把 `""` 变成 `null`，
所以真正会误杀的只有 `ekey` 为字符串 `"null"` 或非空的情况。

实测 8 个关键词共 16 首网易云歌：**16/16 的 `ekey` 都是 `""`，取链 0 失败**。

⇒ 老代码的 ekey 闸门对**网易云不会误杀**；它在 QQ/酷狗/酷我 才会咬人。
⇒ 所以如果用户当时在网易云上放不出声，问题在**播放器那一层**，不是解析层。
   —— 这正是新加的「三层自检」要去照出来的东西。

# 第 13 轮：P0 用户库落盘（收藏 / 最近播放 / 自建歌单）

> 目标：把"歌单页只是内存态"这件事修掉，同时不违背 PLAN.md 里「不做 Room」的结论。

## 一、对照坤音看到的差距

坤音用 Room（`MusicDatabase` / `LocalMusicStore` 1198 行 / `Playlist`）存歌单、收藏、播放状态。
我们 P0 不跟进 Room：这一步的数据量小、结构简单，先上 DataStore + JSON，
等做到「下载记录 + 本地音乐」再一次性迁移，迁移成本更低。

## 二、改了什么

| 改动 | 文件 | 为什么 |
| --- | --- | --- |
| 领域模型 + 端口 | `core/domain/.../model/Library.kt`、`repository/LibraryRepository.kt` | 收藏/最近播放/歌单共用一个 `LibrarySnapshot`，UI 不会再拿到三份不同步的数据 |
| 纯函数规则 | `core/network/.../library/LibraryCodec.kt` | 去重、置顶、截断、脏数据兜底全在这里，纯 JVM 可测 |
| 落盘 | `core/network/.../library/LibraryStore.kt` | DataStore + 写锁；读带 2 秒超时兜底，坏文件不清盘 |
| 实现 | `library/LibraryRepositoryImpl.kt` | 只做「取快照 → 算下一份 → 交 store」 |
| 收藏改道 | `FavoriteRepositoryImpl.kt` | 不再是独立的一份 SharedPreferences；接口签名不变，调用方零改动 |
| 歌单页 | `LibraryScreen.kt`、`LibraryViewModel.kt` | 拆成「我喜欢的 / 我的歌单 / 最近播放」三块 |
| 歌单详情 | `PlaylistScreen.kt`、`PlaylistViewModel.kt`、`MainActivity.kt` | 播放全部 / 单曲移除 / 重命名 / 删除 |
| 播放记录 | `PlaybackRecorderViewModel.kt` | 挂在根布局，歌变化就记一条；不再拿"当前队列"冒充"最近播放" |

## 三、验证（CI 实证，不是"应该能过"）

| 项 | 结果 |
| --- | --- |
| CI run #338 | apk ✅ / native ✅ / **test ❌** |
| #338 失败原因 | `LibraryCodecTest.kt:49` 期望值写错：原列表第一条是 100ms，断言成了 200ms |
| 顺带发现的真问题 | `sanitize` 没按时间排序，「最近播放」顺序只能靠写入端保证 → 已补倒序清洗 |
| CI run #339 | **三个 job 全绿** |
| 新增单测 | `LibraryCodecTest` 16 项，0 失败 |
| 单测总数 | 65 项（core:network 40 / feature:search 16 / feature:player 9） |
| 产物 | release `app-release.apk` 6.2MB、debug 24.8MB |

## 四、还没做

- **没装机点过**：CI 只证明能编译、单测能过。真机行为（首次进入建库、点收藏、杀进程后还在不在）必须装一次才算验完。
- 歌单内拖拽排序、导入导出、下载记录关联，都留给后面的阶段。

# 第 14 轮：P1 在线目录（发现 / 歌单 / 专辑 / 歌手）

> 目标：补上坤音最显眼的那块功能面——能"逛"。此前只能搜索，搜不到就等于没有。

## 一、接口实测（2026-11-29，本机只读探测，先验证再动手）

| 接口 | 实测 | 结论 |
| --- | --- | --- |
| `/api/v6/playlist/detail` | 200，`tracks` 只回 10 首，`trackIds` 200 个 | 全量靠 trackIds |
| `/api/playlist/track/all` | **code 404** | 要登录，**不能用** |
| `/api/song/detail?ids=[...]` | 50 个 id 回 50 首 | 替代路线，单批 50 |
| `/api/toplist/detail` | 200，65 个榜单 | 榜单列表直接可用 |
| `/api/personalized/playlist` | 200，含名字/封面/播放量 | 发现页可用 |
| `/api/album/{id}` | 200，含 songs 与封面 | `/api/v1/album` 的 songs 恒为 0，别用 |
| `/api/v1/artist/{id}` | 200，热门 **50** 首在 `hotSongs` | 字段名不是 songs |
| `/api/artist/albums/{id}` | 200，`hotAlbums` 12 张 | 歌手页专辑网格 |

坑：`/api/song/detail` 返回的 `picUrl` **可能是空串**，不能假设每首都有封面。

## 二、改了什么

| 改动 | 文件 |
| --- | --- |
| 目录领域模型 + 端口 | `domain/model/Catalog.kt`、`repository/CatalogRepository.kt` |
| 目录接口（7 个）+ 纯函数解析 | `source/NeteaseApi.kt`、`source/NeteaseCatalog.kt` |
| 目录数据层（trackIds 缓存 5 分钟、按 id 重排） | `source/CatalogRepositoryImpl.kt` |
| 批量加入歌单（避免 n 首歌 n 次落盘） | `LibraryRepository` + `LibraryCodec.addAllToPlaylist` |
| 发现页 / 在线歌单页 / 专辑页 / 歌手页 | `app/.../DiscoverScreen` `OnlinePlaylistScreen` `AlbumScreen` `ArtistScreen` |
| 共用列表部件 | `app/.../CatalogWidgets.kt` |
| 入口 + 4 条新路由 | `feature/search/SearchScreen.kt`、`app/.../MainActivity.kt` |

## 三、验证过程（含自己踩的两个坑）

| 项 | 结果 |
| --- | --- |
| CI run #341 | apk ❌ / test ❌ |
| 坑 1 | `detailCached` 少写 `suspend`，内部却调 suspend 的 `playlistDetail` |
| 坑 2 | `NeteaseCatalog` 又写了一份 `JsonObject.str/int/long`，而 `ResolveClient.kt` 早有同签名 internal 扩展 → 同包重载歧义，152 条报错 |
| 自查发现的真 bug | 歌手热门歌曲字段是 `hotSongs`，初版按 `songs` 解析 → 歌手页会"永远没有歌且不报错" |
| CI run #342 | **三个 job 全绿** |
| 新增单测 | `CatalogParsingTest` 10 项（含空封面、两套字段名、缺数组、年份换算） |
| 单测总数 | 76 项（core:network 51 / feature:search 16 / feature:player 9） |

## 四、已知限制（都是接口层面的，不是我偷懒）

1. **歌曲没有歌手 id**：`Song` 模型里只有歌手名，所以从歌曲行点不进歌手页；歌手页只能从"发现/搜索联想"之外的路径进——目前是专辑页/歌手页互相进。要打通得给 `Song` 加 `artistId`，那是下一轮的事。
2. 歌单歌曲没有"一次性全量"：每页 50 首，翻到底要手动点「加载更多」（存歌单时会自动补页）。
3. 在线歌单**不能**直接收藏成"我的歌单"以外的东西（收藏夹是本地红心，逻辑不同）。
4. 仍然**没装机点过**——以上全部是编译 + 单测层面的证据。

# 第 15 轮：P2-① 离线下载

> 目标：补上坤音有、我们没有的下载能力。坤音的做法是 1,477 行的 DownloadManager
> 加 SAIF/DocumentFile；这里按自己的红线（不碰 MediaStore）走 SAF + DocumentsContract。

## 一、设计取舍

| 决定 | 理由 |
| --- | --- |
| SAF 目录，不用 MediaStore | 项目红线；而且 SAF 不需要任何存储权限 |
| 单线程顺序下载 | 多路并发在弱网下互相抢带宽，总时长反而更差 |
| 不做前台服务 | 进程结束任务就停。重启后 RUNNING 降级为 PAUSED，用户点继续从断点续传 |
| 失败不自动重试 | 解析服务临时故障时会变成"无限重试一直失败"，更难排查；错误原样交给用户 |
| 任务 id = 歌曲 id + 音质 | 同一首歌的 320k 和 FLAC 是两个文件，只用歌曲 id 会互相覆盖 |
| 移除任务不删文件 | 用户点的是"从列表移除"，不是"删掉我下的歌" |

## 二、断点续传怎么做的

1. 打开目录里同名文件，查已有字节数；
2. 有的话请求带 `Range: bytes=<已有>-`；
3. 服务端回 **206** → 以 `"wa"` 模式追加写；
4. 服务端回 **200** → 说明不支持续传，从头写，**进度如实归零**（不假装续上了）；
5. 提供方不支持追加写 → 同样从头写。

## 三、验证

| 项 | 结果 |
| --- | --- |
| CI run #344 | apk ❌ / test ❌：`FileOutputStream(pfd.fileDescriptor, true)` 编译期解析不到构造器 |
| 修法 | 改用 `ContentResolver.openOutputStream(uri, "wa")`，系统原生支持追加 |
| CI run #345 | **三个 job 全绿** |
| 新增单测 | `DownloadRulesTest` 10 项，0 失败 |
| 单测总数 | **86 项**（core:network 51 → 61） |

## 四、仍然没做的

1. **写入音频标签 / 封面 / 歌词**（坤音有）：要在 C/C++ 侧写 ID3/FLAC 标签，是独立一块。
2. **下载完成后的本地曲库**：目前下载完只是文件躺在你选的目录里，App 内没有"已下载"分类。
3. **没装机验证**：断点续传、SAF 权限持久化这两件事只有真机能验，CI 验不了。

# 第 16 轮：P2-② 逐字歌词

> 目标：补上坤音有的逐字歌词。区别是坤音用 music-lyric-kit 那套 JS 歌词管线，
> 我们沿用项目红线——解析放在 C 里，Kotlin 只做字段切分与分组。

## 一、接口实测（先验证再动手）

| 请求 | 结果 |
| --- | --- |
| `/api/song/lyric`（现用） | 200，**没有 yrc 字段** |
| `/api/song/lyric?...&yv=-1` | 200，yrc 长度 7937 |
| `/api/song/lyric/v1?...&yv=-1&ytv=-1&yrv=-1` | 200，yrc 长度 8201（采用这条） |
| `/api/song/lyric/new` | 404 |

**yrc 是混合格式**，同一个字段里两种行：

```
{"t":-250,"c":[{"tx":"制作人: "}]}          ← JSON 元信息行，必须跳过
[0,10250](0,1700,0)作(1700,1700,0)词        ← [行开始,行时长](字开始,字时长,保留)字
```

逐字翻译（ytlr）对被测歌曲为空，本轮不做。

## 二、实现

| 层 | 改动 |
| --- | --- |
| C | `yieyu_parse_yrc`：跳 JSON 行、解析行头与字块、按字块铺平输出（每条带整行文本）、非法括号兜底防死循环 |
| JNI | `nativeParseYrc`：字段用 0x01 连接，`thread_local` 复用 143KB 缓冲（不进音频线程栈） |
| 领域 | `LyricWord`；`LyricLine.words` 默认空（老代码零改动）；`LyricParser.parseYrc` 默认返回空 |
| 网络 | `/api/song/lyric/v1` + `yv=-1`；`LyricResponseEntity.wordRaw` |
| 仓库 | 降级链：逐字 > 行级(C 解析) > 纯 Kotlin 兜底 |
| UI | 当前行按"唱到第几个字"上色，跟播放位置；`durationMs=0` 时用下一个字补、最后一个字兜底 600ms |

## 三、验证

| 项 | 结果 |
| --- | --- |
| CI run #347（C 解析器批） | **三 job 全绿**，native job 在 x86_64 模拟器上跑了 3 个逐字仪器测试 |
| CI run #348（网络+界面批） | **三 job 全绿** |
| 新增仪器测试 | 字块时间、JSON 元信息行被跳过、无字标签退回行级 |

## 四、没做的

1. **逐字翻译 / 音译**：接口对被测曲目返回空，没数据就先不做，等有样本再说。
2. **迷你歌词窗（LyricWindow）仍是行级**：只有播放页主歌词区逐字。
3. **没装机**：逐字上色是否跟得上、长句是否掉帧，只有真机能看。

# 第 17 轮：修「能取到歌但放不出声」

> 症状：搜索、歌单、下载全部正常，**下载下来的文件能播**，但在 App 里点播放没有声音。
> 下载能下到真字节 ⇒ 取链与网络没问题 ⇒ 问题在播放器这一段。

## 一、对照坤音找到的两处差异

读 `ikunshare/kunyin` 的 `manager/ExoPlayerMediaPlayer.kt`，它只有两句关键：

```kotlin
val mediaItem = MediaItem.fromUri(url)   // 喂的是已解析的真实 http 链接
player.prepare()
```

它**没有**自定义 RenderersFactory、**没有** AudioSink、**没有** AudioProcessor。

我们有两处与它不同，两处都能造成「进度在走、没有声音」：

| # | 我们的做法 | 为什么危险 |
| --- | --- | --- |
| 1 | `yieyu://song/{id}` 伪协议 + ResolvingDataSource 懒解析 | ExoPlayer 无法从 URL 判断容器类型，喂给它的不是媒体地址 |
| 2 | 换掉 AudioSink，插入 C++ 频谱抽头 | 音频处理器写坏时最典型的表现就是"有进度没声音" |

## 二、改法

1. **首曲改用真实直链**（同坤音）：解析完再建 MediaItem；其余曲目保留懒解析给自动切歌用。
   同时给 `resolveFromCache` 加放行：已经是 `http/https` 的 DataSpec 直接透传，
   否则它会把链接最后一段当歌曲 id 去查缓存，永远查不到。
2. **音频管线回到系统默认**：新增 `AUDIO_TAP_ENABLED = false`，
   关闭时 `SpectrumRenderersFactory` 直接 `super.buildAudioSink(...)`。

## 三、验证

| 项 | 结果 |
| --- | --- |
| CI run #350 | ❌ `buildAudioSink` 返回可空类型，重写处声明成非空 → 编译失败 |
| CI run #351 | **三 job 全绿** |
| 真机 | ✅ **用户确认出声** |
| 回归 | 频谱条变空——这是有意关掉的，不是新 bug |

## 四、频谱抽头重写（默认仍关闭）

上一版写回流的问题：`output.asShortBuffer().put()` 的**字节序继承宿主 ByteBuffer**，
而宿主是 Media3 复用缓冲，order 不由我们决定。order 不一致时写出的是字节交换过的样本
——轻则刺耳噪声，重则被当成静音。

新版原则：**不猜字节序**。按小端解释 PCM16，增益改完写回同一份字节缓冲，
最后把原始字节整体 `put` 出去；并且显式消费输入（`inputBuffer.get`）。

是否启用待验证：打开 `AUDIO_TAP_ENABLED` 再听一次——
- 有声音 ⇒ 抽头没问题，之前的锅在伪协议那条路；
- 又变哑 ⇒ 锅在抽头，继续查。

## 五、新增：播放诊断通道

没有 adb / Shizuku / logcat 的情况下，唯一拿得到的证据是文件。
借用户已授权的 SAF 下载目录，把播放状态机变化追加到 **`playback-log.txt`**：

```
song=3396657990 playing=true buffering=false completed=false pos=12400 dur=239000 q=320k err=-
```

去重键是「歌曲 + playing + buffering + completed + error」，不记位置变化，日志不会被刷爆。
写失败一律静默——诊断不能影响播放。
