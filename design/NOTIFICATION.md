# 前台媒体通知（系统 MediaStyle 标准件）

> 现状（2026-12-11 重做）：**纯系统 MediaStyle，不自绘 RemoteViews**。
> 旧自绘版式已删除：它用 `setCustomContentView` + `setStyle(null)` 顶掉
> MediaStyle，锁屏/状态栏拿到的是写死深蓝底（`#FF1B2233`）+ 白字的普通通知，
> 与系统深浅色、动态取色、Android 13+ 媒体面板全部脱节；展开态进度条与
> 收藏按钮恒为 GONE 只剩空高；封面只有 52dp、没图时画灰圆占位。
> 系统模板本来就处理大封面、紧凑三动作、进度插值、锁屏排版与各 ROM 适配，
> 自绘在每个维度都更差。修法是把数据喂对，不是给自绘打补丁。

## 一、结构（谁负责什么）

```
PlaybackService (MediaLibraryService)
 ├─ MediaLibrarySession（player = CarLyricMetadataPlayer 包住的 ExoPlayer）
 └─ YieyuMediaNotificationProvider（MediaNotification.Provider）
     ├─ 文案层级：NotificationPaint（纯计算，单测钉死）
     ├─ 封面：artworkData 同步解码一次并缓存；只有 artworkUri 时
     │        走 ArtworkCache 异步取，到了经 callback 更新通知
     ├─ 取色：封面采样 → accentColor → setColor + setColorized(true)
     └─ 节流：NotificationThrottle 语义指纹，进度/缓冲不触发重建
```

## 二、标准件契约（规则 48 + 仪器测试钉住）

| 项 | 口径 |
| --- | --- |
| 模板 | `MediaStyleNotificationHelper.MediaStyle(session)`，无自绘 RemoteViews |
| 文案 | 歌名=标题、歌手=正文、专辑=副行（歌手缺失时专辑顶正文，不重复） |
| 大图 | `setLargeIcon` 封面位图（采样解码 ≤512px，单条目缓存，不每帧解码） |
| 动作 | 上一首/播放暂停/下一首恒定齐全，`setShowActionsInCompactView(0,1,2)` |
| 图标 | 自绘单色 vector（音符小图标 + 三动作），系统按 alpha 染色；不用启动图标/旧 `ic_media_*` |
| 颜色 | `setColorized(true)` + 封面取色（明度夹紧保文字可读）；无封面退主题默认强调色；不支持的 ROM 自动忽略 |
| 锁屏 | `VISIBILITY_PUBLIC`；渠道 IMPORTANCE_LOW、无声无震动、无角标 |
| 进度 | 不自己刷：MediaSession PlaybackState 带 position+speed，系统插值 |
| 点击 | sessionActivity 带 `EXTRA_OPEN_PLAYER` 进播放页（契约不变） |
| 降级 | 构建异常 → 同模板最小通知（仍三动作）→ 纯标题；异常记 NotificationProbe |

## 三、元数据口径（Android 13+ 面板/锁屏/蓝牙只认这一份）

`ExoMusicPlayer.toMediaItem` 与 `MediaLibraryTree.songMetadata` 同口径喂全：
title/displayTitle、artist/albumArtist/subtitle、albumTitle、
artworkUri（+当前曲附近 artworkData）、durationMs、trackNumber/totalTrackCount、
mediaType=MUSIC、isPlayable。PlaybackState 的 state/position/speed/actions
由 media3 按 Player 状态自动报（play/pause/skip/seek 均在 availableCommands 内），
切歌/seek/暂停时系统自动更新，不需要手动维护。

蓝牙歌词模式（CarLyricMetadataPlayer）只改**会话外报**的 metadata，
通知读 MediaItem 原始 metadata：副标题恒为歌手，两处不打架，
逐句歌词也不会触发通知重建。

## 四、节流规则

指纹 =（songId, isPlaying, playWhenReady, title, artist, album, artworkHash）。
只在语义变化时重建；进度、缓冲、时长、上/下首可用性不触发。
异步封面到达走 `throttle.invalidate()` 强制重建一次。

## 五、测试

1. **单元测试**：`NotificationPaintTest`（文案层级+取色）、
   `NotificationThrottleTest`（节流+invalidate）
2. **仪器测试**：`NotificationControlsTest` 6 例（三动作顺序/紧凑态、
   无 RemoteViews、文案层级、小图标、大图、点击契约）
3. **静态自检**：规则 48（MediaStyle 标准件不变量）；规则 45 保留给
   将来任何通知布局（过滤 bug 已修：旧 `startsWith('notification')`
   永远匹配不到 `yieyu_notification_*`，实际从未生效）
4. **真机**：各 ROM 锁屏样式、colorized 表现、Android 13+ 媒体面板
   只能真机验，见发布前清单
