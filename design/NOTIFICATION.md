# 前台媒体通知（自研规格）

> 现状：`MediaSessionService` 由 Media3 自动生成默认 MediaStyle 通知。
> 能用，但**样式与 App 完全脱节**，且每次 `PlaybackState` 变化都可能触发一次重建。
> 用户要求：前台状态栏要自己写、别卡。
> 这份是规格，实现放在 P4；先定清楚"什么算对"，否则又会变成凭感觉调。

## 一、目标（可验收）

| 项 | 门槛 |
| --- | --- |
| 重建次数 | 切歌 50 次，通知重建 ≤ 切歌次数 + 播放态变化次数（用日志计数核对） |
| 构建耗时 | 单次通知构建主线程耗时 < 3ms（禁止读磁盘、禁止解码位图） |
| 点击响应 | 点通知按钮 → 播放态变化 ≤ 1 帧（打点验证） |
| 样式 | 与 App 主题一致（封面圆角、主色跟随、文案层级），非系统默认模板 |
| 异常 | 没有 `POST_NOTIFICATIONS` 权限时不崩溃，降级为"仅 App 内可见" |

## 二、结构（谁负责什么）

```
PlaybackService (MediaSessionService)
 ├─ MediaSession（已有）
 └─ MediaNotification.Provider（自研实现）
     ├─ buildNotification(): RemoteViews 组装（纯内存）
     ├─ 更新节流器（只在语义变化时重建）
     └─ 动作：上一首 / 播放暂停 / 下一首 / 收藏（PendingIntent → Service）
```

要点：
- **不用系统默认模板**，自己给 `RemoteViews`（`notification_media.xml` + 展开态布局）。
- 封面：从内存缓存取（`BitmapLruCache`），**命中不了就用主题色占位**，绝不在通知构建时解码文件。
- 进度：交给系统（`PlaybackState` 里带 speed，MediaStyle 自己插值），
  **我们不做每秒刷新** —— 这是最常见的耗电与卡顿来源。

## 三、节流规则（决定重建次数）

只在下列"语义变化"时重建：
1. 歌曲 id 变化（切歌）
2. 播放/暂停变化
3. 收藏状态变化
4. 音频会话被系统接管（如通话中断）

**不重建**：进度更新、缓冲状态变化、音量变化、频谱数据。

实现：维护 `lastRenderedKey = (songId, isPlaying, isFavorite, hasPrev, hasNext)`，
与上次相同就直接复用现有 `Notification` 对象（`notify(id, notification)` 都不调用）。

## 四、RemoteViews 布局（紧凑态 + 展开态）

> **实现状态（2026-12-01）**：已落地。布局 `core/player/src/main/res/layout/yieyu_notification_compact.xml`
> 与 `..._expanded.xml`，构建在 `RemoteNotificationViews.kt`，文案与进度在 `NotificationPaint.kt`（6 例单测）。
> 三条硬约束写进了代码注释：只用基础控件、不跨模块引资源、整体 try 失败退回标准样式。
> 规则 45 钉住"引用的 id 必须真的在布局里"——这类错编译期查不出来，只会在真机通知栏炸。
> **未完成**：封面仍是圆角占位（播放链路没有 artwork 管线）；收藏按钮主动隐藏（没有收藏同步）。


紧凑态（高度受系统限制，只放最必要）：
```
[封面 64dp] 标题（1 行，省略号）
            副标题（歌手 · 专辑，1 行）
                              [⏮] [⏯] [⏭]
```
展开态：多一行进度条 + 收藏按钮。

样式规则（与 `design/VISUAL-DIRECTION.md` 一致）：
- 圆角 8dp，封面切圆角在内存里做一次（`RoundedBitmapDrawable`）
- 文字：标题 16sp 中等字重，副标题 12sp 次要色
- 按钮图标用单色 vector（跟随主题色），不用彩色 PNG

## 五、权限与降级

- `POST_NOTIFICATIONS`（Android 13+）：启动后首次播放时请求；
  被拒 → 不崩溃，仅在前台时更新 UI，后台靠 MediaSession 的锁屏控制。
- 前台服务类型 `mediaPlayback` 已声明；`startForeground` 失败要捕获并记录（
  `ForegroundServiceStartNotAllowedException` 在后台启动时可能抛出）。

## 六、测试

1. **单元测试**（纯 JVM）：节流器
   - 相同 key 连调 100 次 → 只渲染 1 次
   - 进度/缓冲变化 → 渲染次数不增加
   - 切歌/播放态变化 → 各渲染 1 次
2. **仪器测试**：构建通知不抛异常；无权限时不崩。
3. **真机**：切歌 50 次看日志计数；锁屏控制可用；通知栏按钮点击 ≤1 帧响应。

## 七、与其它计划的关系

- 交互与手势：`design/INTERACTION.md`
- 视觉方向：`design/VISUAL-DIRECTION.md`
- 阶段：`PLAN.md` 的 P4-2
