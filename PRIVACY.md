# 隐私与权限说明

> 这份文件是**对用户和上架审核都算数**的说明，不是内部备忘。
> 规则 41 会检查：Manifest 里出现的每个权限都必须在本文件有解释，否则自检失败。
> 对应待办：`PROJECT.md` 第 13 项。

## 一句话结论

**没有账号、没有埋点、没有统计 SDK、不上传任何听歌行为。** 你的设置和歌单只存在这台手机上。

## 一、我们收集什么

| 数据 | 是否收集 | 说明 |
| --- | --- | --- |
| 账号 / 手机号 / 邮箱 | ❌ | 应用没有登录体系 |
| 听歌记录 / 播放统计 | ❌ | 没有埋点与上报通道 |
| 设备标识（IMEI / OAID / 广告 ID） | ❌ | 不读取，也不用第三方统计 SDK |
| 崩溃日志 | ❌ 自动 | 崩溃页只在本机展示堆栈，需要你手动决定是否复制出去 |
| 本地音乐库 | ❌ | **不申请任何媒体读取权限**，不走 MediaStore 扫描 |
| 搜索关键词、收藏、下载记录、EQ 曲线、播放设置 | ✅ 仅本机 | 存在应用私有目录（SharedPreferences / DataStore：`music_source`、`yieyu_library`、`playback_state`、EQ 曲线与下载记录各自的存储） |

卸载应用即清除上述全部本机数据；我们这边没有副本可删。

## 二、什么时候联网，数据发给谁

联网只发生在你主动使用时，且**只发给当前配置的音源服务**：

| 场景 | 发出 | 目的地 |
| --- | --- | --- |
| 搜索 / 取歌单 / 取歌词 | 关键词、歌单与歌曲 ID | 当前配置的解析服务（默认见 `BuildConfig.MUSIC_API_BASE_URL`） |
| 播放 / 下载 | 歌曲 ID、音质档位 | 同上（返回音频直链） |
| 封面显示 | 图片 URL | 该 URL 所在站点 |

**第三方服务由你决定**：设置页可以改 API 地址、密钥、卡密头。一旦改成自建或他人服务，数据就流向该服务，按该服务自己的隐私政策处理——这一点我们必须如实说明，不能替你保证。

我们不做的：不上传音频内容、不做音频指纹、不把本地文件传给任何服务。

## 三、权限清单（必须与 Manifest 一致，规则 41 强制）

| 权限 | 用途 | 拒绝/不可用时的降级 |
| --- | --- | --- |
| `android.permission.INTERNET` | 搜索、取流、下载、封面 | 拒绝则只能播放已下载到本机的文件 |
| `android.permission.ACCESS_NETWORK_STATE` | 判断有无网络，决定加载态与重试 | 退化为"直接尝试请求"，失败提示更笼统 |
| `android.permission.WAKE_LOCK` | 锁屏继续播放（前台服务持锁） | 锁屏后可能被系统挂起，播放中断 |
| `android.permission.FOREGROUND_SERVICE` | 后台播放的前台服务 | 退化为仅前台播放，切出去就停 |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK` | 声明服务类型为媒体播放（Android 14+ 必需） | 系统直接拒绝启动服务，只能前台播放 |
| `android.permission.POST_NOTIFICATIONS` | 媒体通知与通知栏控制 | 拒绝后**播放照常**，但没有通知栏控件；锁屏控制可能缺失 |

**没有申请的权限**（这是设计决定，不是遗漏）：`READ_MEDIA_AUDIO`、`READ_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE`、位置、通讯录、相机、麦克风。

## 四、明文流量（已知风险，不是疏忽）

Manifest 里 `android:usesCleartextTraffic="true"` 是开放状态：
允许自建服务用 `http://`（很多人自建网关没有证书）。

风险与计划：解析服务返回的音频直链若走 http，内容可被中间人查看/篡改。
计划是**默认只允许 https，明文需用户在设置里显式打开**（已登记为技术债，见 `PROJECT.md` 第 2 节）。

## 五、你可以在哪看到这份说明

界面内的「关于」页由 P4 统一重建，届时引用 `strings_legal.xml` 里的
`legal_privacy_summary` 与 `legal_notice_*`；仓库里的 `PRIVACY.md` 与 `NOTICE-*.txt` 是权威副本。
