# 交互性能与前台状态栏（自研路线）

> 用户原话：「现在的交互特别卡手，你去查文献、查源码，留其精华去其糟粕，最好能自研。」
> 这份文件是**原则与验收**，不是实现。UI 重建在 P4 做，交互与通知栏一起做；
> 现在写下来，是为了让"卡手"这种模糊感受变成可测量、可违约的硬指标。

## 一、先把"卡手"拆成可测的东西

"卡"至少有四种，混在一起谈永远修不好：

| 类型 | 现象 | 该看什么 |
| --- | --- | --- |
| 离散响应慢 | 点一下，过一会儿才有反馈 | 首次反馈延迟（DOWN → 目标帧呈现） |
| 连续跟手差 | 滑列表时内容"追不上"手指 | 触摸到显示延迟的 P50/P90/P99、丢帧率 |
| 顿挫 | 滑动中有明显一跳 | 长帧数、FrameTimeline 上 `on_time_finish=false` |
| 假流畅 | 帧都按时，但内容整体晚一帧 | Buffer stuffing：`present_type` 与实际呈现时间 |

按 AOSP / 社区整理的口径，端到端要分段看：**采样 → 内核 EventHub → InputReader → InputDispatcher → socketpair → 应用主线程 → Choreographer → RenderThread/GPU → SurfaceFlinger → 面板**。
单看回调耗时必然漏掉两头，所以本项目的验收一律基于**系统跟踪（Perfetto）与 FrameTimeline**，不看"体感还行"。

参考：[触摸延迟、预测与低延迟渲染（android-internals-wiki）](https://raw.githubusercontent.com/Gracker/android-internals-wiki/refs/heads/master/src/part1-fundamentals/ch03-input/02-touch-performance.md)、[MotionEvent](https://developer.android.com/reference/android/view/MotionEvent)、[Choreographer 源码](https://cs.android.com/android/platform/superproject/main/+/main:frameworks/base/core/java/android/view/Choreographer.java)。

## 二、从源码里拿到的四条硬事实（决定我们怎么写）

1. **一帧内的顺序是 input → animation → traversal。**
   `Choreographer.doFrame()` 里 `CALLBACK_INPUT` 排在动画与遍历之前。
   推论：**输入回调里做重活，直接吃掉这一帧的动画和布局时间**。
   所以我们的手势回调只允许：更新一个 `MutableFloatState` / 发一个事件，绝不做 IO、解析、构建对象图。

2. **默认的批处理是朋友，不是敌人。**
   高采样率触控（240/480Hz）会把一个 VSYNC 内的多个 `MOVE` 合批成一个 `MotionEvent`，
   坐标不丢，放在历史样本里（`getHistorySize()` / `getHistorical*()`）。
   系统还会在满足条件时做重采样（目标 `frameTime - 5ms`），让我们拿到的坐标更贴近这一帧。
   推论：**滑动手势不要主动开 `requestUnbufferedDispatch()`** —— 官方文档明确说它不适合多数应用，
   开了会失去重采样、增加唤醒与分发压力，反而更抖。
   只有"手写/绘画"这种局部增量场景才考虑。

3. **主线程阻塞是第一大原因，不是"触摸延迟"。**
   主线程跑磁盘 IO、数据库、`runBlocking`、`SharedPreferences.commit()`，
   `wq`（等待队列）就会堆积，表现为"点了没反应"。这类问题在 Perfetto 里一眼可见。

4. **帧号与输入事件的归属不是一一对应。**
   一帧通常只关联一枚输入 ID，中间的 `MOVE` 可能没有独立归因。
   所以判断"是否跟手"必须同时看事件序列和呈现时间，不能只看"每帧有没有超时"。

## 三、我们的对策（分四层，逐层可验收）

### 1) 主线程纪律（红线，静态检查）

- 主线程禁止：`runBlocking`、`Thread.sleep`、`.commit()`（SharedPreferences）、同步网络/文件 IO、
  `SystemClock.sleep` 轮询。→ 已加自检规则 26。
- 组合（Composable）函数体内禁止启动协程副作用去写共享状态（应放进 `LaunchedEffect` + 状态提升）。
- 列表项内部禁止 `remember` 里做重计算；重计算一律 `derivedStateOf` 或 `remember(key)` 缓存。

### 2) 手势层自研（而不是给每个控件各挂一套）

现状是"哪儿需要哪儿写 `pointerInput`"，同一手势在不同页面判定不同，观感就会忽快忽慢。
自研一个**统一手势协议**：

- 单一 `GestureHost` 接管 `VerticalDrag / HorizontalDrag / Tap / LongPress`，
  以"方向锁定 + 位移阈值"裁定归属，**一旦裁定就不再反复横跳**（跨阈值只发一次 `ACTION_CANCEL` 语义）。
- 滚动采用**惯性由我们自己插值**（跟随 `Animatable` + `DecayAnimation`），
  不在 `MOVE` 回调里直接改偏移，避免一帧多写。
- 跟随位置用 `Animatable` 或 `Animatable<Float>` 的 `snapTo` 统一入口，保证一帧只提交一次。
- 断言：同一次滑动的位移更新次数 ≤ 帧数；不得出现同一帧内两次 `animateTo`。

> 为什么自研而不是直接用 `LazyColumn` 的默认滚动：我们要在滑动时**同步驱动背景取色、
> 唱片旋转、歌词高亮**三件事，默认滚动只给一个 offset，各自去监听就会重复计算。
> 自研滚动层可以只算一次 offset，再分发出去（"一处计算，多处消费"）。

### 3) 列表与重组（Compose 侧）

- 稳定入参：列表项参数必须是稳定类型（`data class` + 不可变集合），否则每帧重组。
- `key` 必写：`items(list, key = { it.id })`，避免复用时错位导致"整列重建"。
- 布局只量一次：滑动中禁止 `requestLayout()` 类操作（改宽度/换行），尺寸变化一律用 `animate*AsState`。
- 高频动画走 `graphicsLayer`（`translationX/scale/alpha`），不要改布局属性。
- 首帧优先：页面进入时先画骨架，数据到了再替换（避免白屏等待被感知成"卡"）。
- Baseline Profile：P4 期间补一个启动 + 滑动场景的 profile，随 APK 发布。

### 4) 前台状态栏（媒体通知）自研

现状：`MediaSessionService` 由 Media3 自动生成默认 MediaStyle 通知 —— 能用，但
样式与 App 完全脱节，且每次 `PlaybackState` 变化都可能触发一次通知重建。

自研要点：

- 用 `MediaSession` + 自己的 `MediaNotification.Provider`（Media3 提供该扩展点），
  通知内容用**自绘 `RemoteViews`**：封面、标题、副标题、进度、播放/上一首/下一首、收藏。
- **节流**：通知只在 `播放/暂停 / 切歌 / 收藏变化` 时重建；进度条不做每秒刷新
  （MediaStyle 的进度由系统按速度插值，不需要我们推）。
- 前台服务类型 `mediaPlayback` 已声明；Android 13+ 需要 `POST_NOTIFICATIONS` 运行时权限，
  被拒时**不能崩溃**，改为只播前台可见状态（已声明权限，需在 UI 层补请求）。
- 锁屏/通知栏的封面必须复用内存缓存里的位图，禁止在通知构建时读磁盘。
- 断言：连续切歌 50 次，通知重建次数 ≤ 切歌次数 + 播放状态变化次数（用日志计数验证）。

## 四、怎么测（不靠体感）

| 指标 | 工具 | 我们定的门槛 |
| --- | --- | --- |
| 滑动跟手延迟 P50 / P90 | Perfetto：`android_input_events` 的 `end_to_end_latency_dur` | P50 ≤ 2 帧，P90 ≤ 3 帧（按设备实际刷新率换算） |
| 长帧率 | `dumpsys gfxinfo <pkg> framestats` / JankStats | 滑动 10 秒，长帧 ≤ 1% |
| 主线程阻塞 | Perfetto 主线程 Running/Runnable 叠加输入轨道 | 输入回调内单次 > 2ms 的片段数量为 0 |
| 通知重建 | 自研计数日志 | 见上一节断言 |

配套工具（P4 一起做）：`tools/jank-report.mjs`——把 `adb shell dumpsys gfxinfo` 的 framestats
解析成 P50/P90/长帧表，输出一行结论，和现有 `tools/conv-check.mjs` 一样的"一条命令给结论"风格。

## 五、明确不去做的（去糟粕）

- 不做"全屏无缓冲分发"：普通滚动反而更抖，官方文档已明确。
- 不做自己的一套滚动物理去对抗系统：惯性曲线沿用平台手感，只在**分发与合成**上做自研。
- 不给每个页面各写一套手势：统一到 `GestureHost`。
- 不用 `LiveData` / 事件总线驱动高频 UI：一律单向状态 + 单次消费。
- 不为"看起来高级"加毛玻璃实时模糊：中低端机直接掉帧；用静态渐变 + 半透明卡片替代。

## 六、与其它计划的关系

- 视觉与版式：`design/VISUAL-DIRECTION.md`、`design/UI-PATTERNS.md`
- 重建步骤：`design/UI-REBUILD.md`
- 阶段位置：`PLAN.md` 的 **P4（UI 重建）**，交互与通知栏同批做；
  性能门槛作为 P4 的验收项，不达标不算完成。
