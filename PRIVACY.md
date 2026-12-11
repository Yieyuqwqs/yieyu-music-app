# 隐私与权限说明

> 这份文件是**对用户和上架审核都算数**的说明，不是内部备忘。
> 规则 41 会检查：Manifest 里出现的每个权限都必须在本文件有解释，否则自检失败。
> 对应待办：`PROJECT.md` 第 13 项。

## 一句话结论

**没有自有账号体系、没有埋点、没有统计 SDK、不上传任何听歌行为。** 可选的平台账号登录（网易云/QQ 等）在各平台官方页面完成，密码不经过本 App；登录 Cookie 只加密保存在这台手机上。你的设置和歌单只存在这台手机上。

## 一、我们收集什么

| 数据 | 是否收集 | 说明 |
| --- | --- | --- |
| 账号 / 手机号 / 邮箱 | ❌ | 无自有账号体系；平台登录在官方页面完成，密码不经过本 App |
| 平台登录 Cookie | ✅ 仅本机 | 你主动登录后加密保存在本机（EncryptedSharedPreferences），只发往对应平台自有域名，不上传、不进备份、不写日志；退出登录即删除 |
| 听歌记录 / 播放统计 | ❌ | 没有埋点与上报通道 |
| 设备标识（IMEI / OAID / 广告 ID） | ❌ | 不读取，也不用第三方统计 SDK |
| 崩溃日志 | ❌ 自动 | 只存本机、绝不自动上传；查看/分享的都是脱敏版（cookie/token/直链签名抹除，落盘前即脱敏），分享由你在系统面板决定 |
| 本地音乐库 | ❌ | **不申请任何媒体读取权限**，不走 MediaStore 扫描 |
| 搜索关键词、收藏、下载记录、EQ 曲线、播放设置 | ✅ 仅本机 | 存在应用私有目录（SharedPreferences / DataStore：`music_source`、`yieyu_library`、`playback_state`、EQ 曲线与下载记录各自的存储） |

卸载应用即清除上述全部本机数据；我们这边没有副本可删。

## 二、什么时候联网，数据发给谁

联网只发生在你主动使用时，且**只发给当前配置的音源服务**：

| 场景 | 发出 | 目的地 |
| --- | --- | --- |
| 搜索 / 取歌单 / 取歌词 | 关键词、歌单与歌曲 ID | 当前配置的解析通道：平台官方接口直连 / 解析服务（默认见 `BuildConfig.MUSIC_API_BASE_URL`）/ 你导入的 JS 自定义源脚本所请求的地址 |
| 播放 / 下载 | 歌曲 ID、音质档位 | 同上（返回音频直链）；平台 Cookie 只发往对应平台自有域名（https 白名单注入） |
| 封面显示 | 图片 URL | 该 URL 所在站点 |
| 下载字体 | 无账号信息 | 官方源（GitHub / Google Fonts），完整字体文件 + SHA-256 校验 |
| 检查更新 | 无账号信息 | GitHub Releases API（只查版本，不自动下载安装） |

**第三方服务由你决定**：设置页可以改 API 地址与密钥，也可以导入 LX 格式 JS 自定义源脚本。脚本在沙箱运行（QuickJS，只许发受限网络请求，不碰文件/账号 Cookie/反射），但它请求什么地址由脚本决定。一旦改成自建/他人服务或导入他人脚本，数据就流向该服务/脚本，按其自己的隐私政策处理——这一点我们必须如实说明，不能替你保证。

**备份文件**：由你主动导出，含歌单/收藏/设置（含问候昵称、字体与音效预设选择）；不含解析服务密钥、平台 Cookie、背景图/视频壁纸文件与本机路径。

我们不做的：不上传音频内容、不做音频指纹、不把本地文件传给任何服务。

## 三、权限清单（必须与 Manifest 一致，规则 41 强制）

| 权限 | 用途 | 拒绝/不可用时的降级 |
| --- | --- | --- |
| `android.permission.VIBRATE` | 敲击切歌成功与番茄专注结束的震动反馈；普通权限无弹窗，只在用户开启敲击切歌/完成专注时震动 | 不可用时只是没有震动反馈，切歌与专注提醒照常 |
| `android.permission.INTERNET` | 搜索、取流、下载、封面 | 拒绝则只能播放已下载到本机的文件 |
| `android.permission.ACCESS_NETWORK_STATE` | 判断有无网络，决定加载态与重试 | 退化为"直接尝试请求"，失败提示更笼统 |
| `android.permission.WAKE_LOCK` | 锁屏继续播放（前台服务持锁） | 锁屏后可能被系统挂起，播放中断 |
| `android.permission.FOREGROUND_SERVICE` | 后台播放的前台服务 | 退化为仅前台播放，切出去就停 |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK` | 声明服务类型为媒体播放（Android 14+ 必需） | 系统直接拒绝启动服务，只能前台播放 |
| `android.permission.POST_NOTIFICATIONS` | 媒体通知与通知栏控制 | 拒绝后**播放照常**，但没有通知栏控件；锁屏控制可能缺失 |
| `android.permission.SYSTEM_ALERT_WINDOW` | 桌面歌词悬浮窗（在其他应用上方显示歌词）；只有用户在设置里主动开启桌面歌词时才申请，不开启不申请 | 拒绝后桌面歌词不可用，**其余功能不受影响**（播放、通知栏控制、应用内歌词照常） |
| `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 设置页「允许后台运行」按钮直达系统放行框，避免息屏被电池优化杀后台导致锁屏播控消失；只有用户主动点按钮时才请求 | 拒绝后播放照常，但息屏久了可能被系统杀后台，锁屏/状态栏播控随之消失 |
| `android.permission.RECORD_AUDIO` | 练歌模式录音与音高检测；只有用户主动进入练歌并授权时才用，录音只存本机缓存 | 拒绝后练歌不能录音/打分，伴奏与播放照常 |
| `android.permission.CHANGE_WIFI_MULTICAST_STATE` | DLNA 投屏时接收 SSDP 组播发现电视/音箱；只在用户主动搜索设备时持有组播锁 | 不可用时 DLNA 发现不到设备，其余功能不受影响 |
| `android.permission.ACCESS_WIFI_STATE` | DLNA 投屏判断 WiFi 状态辅助发现 | 不可用时 DLNA 发现可能失败并如实报错 |
| `android.permission.RECEIVE_BOOT_COMPLETED` | 开机后恢复音乐闹钟排程 | 不可用时重启后闹钟不自动恢复，需打开应用重新排程 |
| `android.permission.USE_FULL_SCREEN_INTENT` | 音乐闹钟到点在锁屏弹出全屏响铃页 | 拒绝后闹钟仍响，但只走通知不全屏弹出 |
| `android.permission.WRITE_SETTINGS` | 铃声剪辑设为系统默认铃声；只有用户主动点设置铃声时才引导授权 | 拒绝后可导出铃声文件手动设置，不影响剪辑 |

**没有申请的权限**（这是设计决定，不是遗漏）：`READ_MEDIA_AUDIO`、`READ_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE`、位置、通讯录、相机。

## 四、明文流量（已知风险，不是疏忽）

Manifest 里 `android:usesCleartextTraffic="true"` 是开放状态：
允许自建服务用 `http://`（很多人自建网关没有证书）。

风险与应对（**已实现**）：解析服务返回的音频直链若走 http，内容可被中间人查看/篡改。
所以代码层默认**拦截所有明文请求**，只放行 https；确实用免证书自建网关时，
需要在「设置 → 解析服务 → ALLOW_HTTP」里显式打开。被拦截时的提示会说明原因与放行位置，
不会只给一个干瘪的连接失败。规则 43 会检查这三处（开关默认值 / 守门人 / 是否真的挂上）有没有被改回去。

## 五、你可以在哪看到这份说明

应用内「设置 → 关于」含隐私政策、开源许可（点开可看随包附带的许可证全文，
在 `app/src/main/assets/licenses/`，含字体 OFL、Lyricon/Steam Audio/AutoEq/
OpenAIR 的 NOTICE）与崩溃日志查看/分享。仓库里的 `PRIVACY.md` 与
`NOTICE-*.txt` 是权威副本，应用内文案与之对齐。
