# UI 重建计划（旧骨架作废）

> 用户决定：**大改**。所以不是"在现有界面上调间距"，而是**旧 UI 骨架整体作废、
> 按新设计系统重建**。这份文件说明：什么作废、什么保留、按什么顺序重建、怎么验收。
>
> 状态：**只定计划，不动代码**。等 P4 开工时执行。

---

## 一、作废清单（旧骨架，重建时删除或重写）

### `core:ui` 的旧骨架（506 行，全部重写）

| 文件 | 处置 | 原因 |
| --- | --- | --- |
| `AppBackground.kt` | **删** | 纯 Canvas 渐变，平、灰、闷；新方案是封面取色渐变 + 可选图片 |
| `Glass.kt` | **删** | 玻璃参数是假的（底下无可透内容），按新规格重写 |
| `FluidBackground.kt` | **删** | 与 `AppBackground` 重复，两套背景并存本身就是问题 |
| `CoverPalette.kt` | **保留并升级** | 取色逻辑可用，但要接进主题（现在接了没用） |
| `ImmersiveLyrics.kt` | **重写** | 只做逐字上色，没有动效；按新规格重做（弹性/模糊/行切换） |
| `AppTheme.kt` | **重写** | 单一浅色主题 → 双主题 + 四层表面 + 封面色驱动 |
| `Formatters.kt`、`ImageLoaderHolder.kt` | **保留** | 纯工具，与外观无关 |

### 页面层（布局全部重排）

| 页面 | 处置 |
| --- | --- |
| `PlayerScreen.kt`（玩家页 400+ 行） | 重写：三段式 + 大封面 + 可折叠歌词 |
| `SettingsScreen.kt` / `SettingsSourceScreen.kt` | 重写：索引 + 子页 + 搜索 |
| `LibraryScreen` / `DiscoverScreen` / `DownloadScreen` / `PlaylistScreen` / `AlbumScreen` / `ArtistScreen` / `OnlinePlaylistScreen` | 重排：统一栅格与卡片规格 |
| `MiniPlayer.kt` | 重写：72dp 标准形态 |
| `QueueScreen.kt` / `EqEditor.kt` | 重排：按 UI-PATTERNS 规格 |
| `CatalogWidgets.kt` | 重写：卡片/区块标题统一 |

### 不动的部分（重建时**一行都不该改**）

| 层 | 理由 |
| --- | --- |
| `core:domain`（模型、端口、纯函数） | 与 UI 无关 |
| `core:native`（C/C++） | DSP 与界面无关 |
| `core:player`（ExoPlayer 封装） | 只暴露状态，不关心怎么画 |
| `core:mvi`（UiState / Intent / Reducer 基类） | MVI 架构保留，重建的是 View 层 |
| `core:network` / 数据层 | 与 UI 无关 |
| 所有 ViewModel + Reducer 的**业务逻辑** | 只改它们暴露给 UI 的字段，不改判断逻辑 |
| 全部测试与 CI | 回归网必须保留 |

**关键边界**：这次重建是「替换 View 层 + 设计系统」，**不是重写业务**。
如果重建过程中发现要动 ViewModel 的业务判断，说明设计确实缺数据，再单独立项。

---

## 二、新的设计系统目录（先建地基，再盖房）

```
core/ui/
├── theme/
│   ├── Color.kt       四层表面 + 三档文字 + 强调色生成（封面驱动）
│   ├── Type.kt        字号阶梯（4 级），字体族可切换
│   ├── Shape.kt       圆角四级：4 / 12 / 20 / 28
│   ├── Space.kt       间距令牌：4 / 8 / 12 / 16 / 24 / 32
│   └── YieYuTheme.kt  双主题（深/浅）+ 动态取色注入
├── component/
│   ├── Surface.kt     四层表面容器
│   ├── GlassPanel.kt  玻璃卡（有 blur / 无 blur 两套参数）
│   ├── SongRow.kt     列表行（图标 + 标题 + 副标题 + 箭头，72dp）
│   ├── SectionHeader.kt 分组标题（12sp 主题色）
│   ├── ProgressLine.kt  进度条（48dp 触控区，两端固定宽时间）
│   ├── Spectrum.kt    频谱（64dp，sqrt 映射，独立重组域）
│   └── LyricView.kt   逐字歌词（弹性/模糊/行切换）
└── (旧文件在重建时删除)
```

**规矩**：页面里**不许出现裸数字**（`16.dp` 这种）。全部从 `Space` / `Shape` / `Color` 取。
这条能防止"又变回一堆不一致的魔法数字"。

---

## 三、施工顺序（每步都能单独验收）

| 步骤 | 内容 | 验收 |
| --- | --- | --- |
| **S1** | 设计令牌（Color/Type/Shape/Space）+ 双主题 | 写一个 demo 页，四层表面/四级圆角/四种字号能一眼分辨 |
| **S2** | 组件库（Surface/GlassPanel/SongRow/SectionHeader/ProgressLine） | demo 页拼出"一个列表 + 一个卡片 + 一个进度条"，间距全来自令牌 |
| **S3** | 背景系统（封面取色渐变 + 可选图片 + 600ms 过渡） | 换歌 demo：主色与背景跟着变 |
| **S4** | 播放页重写（三段式） | 封面不贴边、控制区 48dp 命中、进度不抖 |
| **S5** | 设置重建（索引 + 子页 + 搜索） | 从索引进任意子页能返回，搜索能过滤 |
| **S6** | 列表类页面重排（库/发现/下载/歌单/专辑/歌手） | 统一栅格，卡片 1:1，间距一致 |
| **S7** | 迷你播放器 + 转场 | 点封面进播放页有连续放大转场 |
| **S8** | 歌词动效重写 | 逐字弹性 + 行切换，不在当前行播时不吃 CPU |

S1~S3 是**地基**，必须先做完再动任何页面；否则又会变成"零件堆砌"。

---

## 四、风险与对策

| 风险 | 对策 |
| --- | --- |
| 重建期间界面处于"半新半旧" | 分模块替换，每步可回滚（git 分支 + 每次一个 commit） |
| 删了旧文件发现还有引用 | 先 `grep` 引用点再删；规则 7（引用检查）会兜底 |
| 新组件又长出一堆魔法数字 | 令牌 + 代码评审时 grep `\.dp` 出现次数 |
| 大改影响已通过的测试 | 测试只覆盖业务层，View 层测试另有少量；重建前先冻结 UI 测试 |
| 改完更难看 | S1 先做 demo 页，你先看 demo 再继续 |

---

## 五、和另外两份文档的关系

- `design/UI-PATTERNS.md`：**尺寸与间距**的法律（8dp 栅格、48dp 触控、72dp 行高）
- `design/VISUAL-DIRECTION.md`：**颜色与质感**的法律（四层表面、圆角四级、玻璃参数、对比度）
- `design/UI-REBUILD.md`（本文）：**施工顺序与作废边界**

三份一起构成 P4 的施工图。
