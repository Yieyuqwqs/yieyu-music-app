# AudioFocus 形式化验证（TLA+）

对象：`core/player/src/main/java/com/yieyu/core/player/playback/AudioInterruptionPolicy.kt`
（以 HEAD `1f8febe` 为准抽离）。该类本就是不依赖 Android API 的纯状态机，
是全仓最适合形式化的一块：状态有限、入口有限、输出是一个 `Decision` 值。

文件：

- `AudioFocus.tla` —— 模型 + 不变量
- `AudioFocus.cfg` —— TLC 配置（穷举全部可达状态，逐条查不变量）

## 怎么跑

需要 Java + [tla2tools.jar](https://github.com/tlaplus/tlaplus/releases)：

```sh
cd formal/tla
java -jar /path/to/tla2tools.jar -config AudioFocus.cfg AudioFocus.tla
```

> **验证状态（如实标注）**：本机无 Java，**TLC 尚未在本地跑过**，请在 CI 里跑
> （例如加一个 job：装 JDK、下载 tla2tools.jar、执行上面命令，非零退出即红）。
> 落笔前用一个一次性的 Python 镜像做了穷举自洽检查（脚本未入库，见下
> 「已做的验证」），它证明的是模型逻辑自洽，**不替代 TLC 对 .tla 文件本身的检查**
> ——TLA 语法/语义层面的笔误只有 TLC 能抓，CI 首次跑通前请勿把本文当已证。

## 抽离方法

一一对应，不发明策略，不加调用顺序假设：

| Kotlin | TLA+ |
|---|---|
| `behavior`（PAUSE/DUCK/NONE） | `behavior` |
| `pauseOnNoisy` / `isDucked` / `resumeOnGain` / `focusHeld` | 同名布尔变量 |
| `onUserPlay()` | `UserPlay` |
| `onRequestResult(GRANTED/DELAYED/FAILED)` | `RequestGranted` / `RequestDelayed` / `RequestFailed` |
| `onUserPause()` / `onStop()` | `UserPauseOrStop("UserPause" / "Stop")`（Kotlin 里后者委托前者） |
| `onFocusChange(GAIN/LOSS/LOSS_TRANSIENT/LOSS_TRANSIENT_CAN_DUCK, intendsPlay)` | `Gain` / `Loss` / `LossTransient` / `CanDuck`，`intendsPlay` 为环境实参 |
| `onNoisy(intendsPlay)` | `Noisy`，`intendsPlay` 为环境实参 |
| `onSettingsChanged(newBehavior, newPauseOnNoisy, intendsPlay)` | `SettingsChanged`，三实参皆环境选择 |
| 返回的 `Decision` 六字段 | `lastDecision` 记录（幽灵变量，见下） |
| `DUCK_FACTOR = 0.2f` / `1f` | `duckFactor ∈ {20, 100}`（百分比整数，避开 TLC 实数支持的坑） |

细节对齐点（逐入口核对过 Kotlin 源码）：

- `decision()` 的 `duckFactor` 读的是调用时刻的 `isDucked`；每个入口都在
  `isDucked` 定稿后才调它，所以模型里传的恒为后置 `isDucked`。
- GAIN 分支不用 `intendsPlay`，模型照抄（实参只进快照，不参与转移）。
- `onSettingsChanged` 的分支顺序（切 NONE → 从 NONE 切回 → 压低中切 PAUSE
  → 其余）原样保留，包括不可达组合下的优先级。
- 初始状态：构造器两参数任意（默认 PAUSE/true 只是其中一种），其余为假。

### 环境模型：故意过近似

`Next` 允许任意入口、任意实参、任意顺序——包括真实系统不会发的事件
（如没请求过就收到 GRANTED、NONE 档收到 LOSS_TRANSIENT）。
真实 `AudioInterruptionController` 有更强的约束（`onRequestResult` 只在
请求后同步回调、全部入口在主线程、系统只给焦点持有者发打断事件）。
**不假设这些约束**，好处是：在这个过近似下成立的不变量，真实调用下必然
成立；代价是有些「听起来该成立」的性质证不了（见下「证不了的」，
每条都给了反例轨迹，恰好标出策略对调用方/系统的隐含假设）。

### 幽灵变量

三个变量不影响策略转移，只为把时序性质写成状态不变量（TLC 查状态不变量
最直接）：

- `lastDecision`：上一入口返回的 Decision，断言输出就读它；
- `lastAction` / `prev`：上一入口名 + 执行前状态快照（含 `intendsPlay` 实参）；
- `resumeCause`：`resumeOnGain` 是被谁武装的
  （`Delayed` / `Transient` / `CanDuckPause` / `SettingsDuckToPause`），
  解除武装时回到 `"None"`。它把「续播必须有来源」变成可查的账本。

## 能证的（不变量清单）

核心四组（其余见 .tla 内注释，共 28 条（含 TypeOK），cfg 逐条启用）：

1. **永不无故续播**：`NoUncausedResume` —— `resume` 只出现在 GAIN，且事前
   `resumeOnGain` 已武装、当时不在压低中、武装来源明确；
   `ResumeArmingConsistency` —— 武装当且仅当有来源（四个来源之外无处武装）；
   `TransientArmsOnlyWhenIntending` / `CanDuckPauseArmsOnlyWhenIntending`
   —— 打断前没播放意图就不武装（停着的播放器不会自己响）。
2. **拔耳机 / 永久丢失 / 用户暂停后不自动续播**：`NoisyNeverResumes`、
   `PermanentLossNeverResumes`、`UserPauseReleasesFocus`、`FailedNeverResumes`
   都断言这些入口解除武装（`resumeCause = "None"`）且不持有焦点；
   与第 1 组组合即得时序结论：这些事件之后，不经四个来源重新武装，
   任何后续 GAIN 都不会触发续播。迟到的 GAIN 还被单独挡住
   （`UnexpectedGainIgnored`：不认领焦点、不续播——这正是 Kotlin 注释里
   防的「和已接管的播放器一起出声」）。
3. **duck 一致性**：`DuckConsistency` —— `isDucked <=> duckFactor = 20`；
   `DuckedOnlyInDuckBehavior` —— 只有 DUCK 档能处于压低中；
   `CanDuckDuckOnlyLowersVolume` —— DUCK 档导航打断只压音量不暂停。
4. **焦点纪律与 Decision 互斥**：`RequestOnlyWhenNotNone`（NONE 档不请求、
   不重复请求）、`AbandonImpliesNotHeld`、`SettingsToNoneReleases` /
   `UserPlayInNoneReleases`（切共同播放放掉一切）、
   `PauseResumeExclusive` 等五条字段互斥/蕴含（pause 与 resume 永不同时等）。

另有精确公式一条：`ExpectedGainResumesExactlyWhenArmed` —— 预期中的 GAIN
续播当且仅当「事前武装且未压低」，不多不少。

## 证不了的（如实清单）

### 在过近似环境下为假的（反例即隐含假设）

这些性质听起来合理，但在「任意入口任意顺序」下有反例；反例轨迹都依赖
真实系统/Controller 不会发出的事件。是否要给策略加防御性守卫，是代码
层面的决定，本模型不替它做主，只把假设标出来：

- `behavior = "NONE" => ~focusHeld` 为假。
  反例：初始 NONE → `RequestGranted`（没请求过却收到授予）即持有焦点；
  或 NONE 下 `LossTransient(intendsPlay=TRUE)` 后 `Gain` 也会认领焦点并续播。
  隐含假设：NONE 档不会收到请求结果/焦点事件（从未请求、切档时已放弃）。
- `behavior = "NONE" => ~resumeOnGain` 为假。
  反例：NONE 下 `LossTransient(intendsPlay=TRUE)` 直接武装续播
  （Kotlin 只在 CAN_DUCK 分支对 NONE 做了显式不干预，LOSS/TRANSIENT 没挡）。
- `isDucked => focusHeld` 为假。
  反例：初始 DUCK → `CanDuck(intendsPlay=TRUE)` 未持有焦点也能压低。
  隐含假设：系统只给焦点持有者发 CAN_DUCK。
- `resumeOnGain => ~focusHeld`、以及「压低与武装不能共存」为假。
  反例：DUCK 下 `LossTransient(TRUE)` 武装 → `CanDuck(TRUE)` 压低
  （武装不清除）→ `Gain` 只恢复音量、**不续播**且消费掉武装。
  这条序列真实系统基本不会发（已临时丢失又来可压低打断），但它揭示了
  GAIN 的优先级语义：压低恢复优先于续播，两者只能兑现一个。

### 模型范围之外的

- **活性**：不声称「GAIN 终将到来 / 终将续播」——无公平性假设，
  `Spec` 只有安全性。续播是许可，不是义务。
- **Controller 执行层**：Decision 的执行顺序、duck 平滑动画（250ms）、
  `isApplyingDecision` 防自触发、`released` 标志、主线程约定——都不在
  策略状态机内，未建模。
- **`intendsPlay` 的真实性**：它由播放器 `playWhenReady` 等状态算出，
  算错了模型无从知道；模型只保证「给定 intendsPlay，决策正确」。
- **Android 系统行为**：延迟授予的兑现、广播投递、老系统（API 24/25）
  系统代 duck 等，未建模。
- **时序/数值**：淡入淡出包络与 duck 增益相乘、系数平滑过程，未建模；
  `duckFactor` 只建模目标值（20/100）。

## 已做的验证（Python 镜像穷举，TLC 待 CI）

落笔前写了一次性 Python 镜像（与 .tla 同转移关系，脚本放临时目录未入库），
从全部初始状态 BFS 穷举：

- 可达状态 **2022** 个（含幽灵变量），每状态 28 个环境动作，
  共检查 **56616** 条转移；
- 上面 28 条不变量在镜像上**全部通过**；
- 上面 4 条「证不了」的性质在镜像上**确实被反例推翻**（轨迹即文中所列）；
- 非空洞性见证齐全：续播（80 个状态）、压低（250）、请求焦点（54）、
  放弃焦点（240）、清播放意图（180）均可达，四个武装来源均可达，
  13 种 `lastAction` 均可达——不变量不是靠「什么都发生不了」蒙混过关的。

镜像与 .tla 是同一逻辑的两份手写实现，互为转写检查；但镜像过 ≠ .tla
语法对。**CI 首次跑通 TLC 才是这份模型的正式验证**，跑通后请把本节
更新为 TLC 的实际状态数/耗时。

## 轨迹回放对拍建议（下一步）

模型与 Kotlin 是两份实现，最怕悄悄漂移。建议按性价比排序：

1. **随机序列对拍（最便宜，先做）**：在现有单测里加一个属性测试——
   随机生成入口序列（含随机 `intendsPlay`/设置实参），喂给真实
   `AudioInterruptionPolicy`，同时喂给一个与 .tla 同构的参考实现
   （或直接断言本文 28 条不变量对每步的 Decision 与公开状态成立；
   `resumeOnGain`/`focusHeld` 是 private，可只断言 Decision 层 +
   `isDucked`/`behavior`/`pauseOnNoisy`）。几万条随机轨迹即可，
   改策略时自动报警。
2. **真机轨迹回放**：Controller 侧加一个可开关的日志（入口名 + 实参 +
   Decision），真机复现打断场景后把轨迹喂回单测重放，断言 Decision
   序列一致；轨迹文件可入库作回归样本。进一步可写 TLA+ 的 trace
   validation 模块（把轨迹编码为常量序列，TLC 检查它是否为模型的一条
   合法行为），但性价比低于第 1 条，先不做。
3. **变异检查（可选）**：故意改坏策略一处（如 GAIN 时不查 `wasDucked`、
   拔耳机时不清武装），确认不变量/对拍测试能抓到——抓不到的不变量
   等于没写。
