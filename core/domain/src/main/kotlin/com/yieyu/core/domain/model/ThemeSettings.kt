package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.sha256Hex

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteOr
import com.yieyu.core.domain.util.finiteOrNull

/** 全 App 字体。全部完整字库、绝不子集化（缺字混排系统字体体验太差）：包内不带任何 CJK 字体（体积），
 * 五款全部首次选中时从官方源下载完整文件到本机缓存（SHA-256 校验，离线可用、可删除），默认系统字体。 */
enum class AppFont(
    val label: String,
    /** 下载文件名；null = 系统字体 */
    val fileName: String?,
    val downloadUrl: String?,
    val sha256: String?,
    val sizeBytes: Long,
) {
    SYSTEM("系统默认", null, null, null, 0L),
    LXGW_WENKAI(
        "霞鹜文楷",
        "LXGWWenKai-Regular.ttf",
        "https://raw.githubusercontent.com/lxgw/LxgwWenKai/main/" +
            "fonts/TTF/LXGWWenKai-Regular.ttf",
        sha256Hex(0x2d73eea94ad80899uL, 0x9d90c0000c239a84uL, 0xa33b09d4bc6ab6c5uL, 0xb8bbf1eda8a7fc8buL),
        25_928_940L,
    ),
    NOTO_SERIF(
        "思源宋体",
        "NotoSerifCJKsc-Regular.otf",
        "https://raw.githubusercontent.com/notofonts/noto-cjk/main/" +
            "Serif/OTF/SimplifiedChinese/NotoSerifCJKsc-Regular.otf",
        sha256Hex(0x2a2eae2628df8355uL, 0x6c54018c41e20fa5uL, 0x32c1b862c5256ae8uL, 0xb3f23feb918d12cauL),
        24_543_080L,
    ),
    MA_SHAN_ZHENG(
        "马善政毛笔",
        "MaShanZheng-Regular.ttf",
        "https://raw.githubusercontent.com/google/fonts/main/" +
            "ofl/mashanzheng/MaShanZheng-Regular.ttf",
        sha256Hex(0x6d2546bb189c732auL, 0x8ca29af9e22457b1uL, 0x52387d158aa459e4uL, 0xac2ce1e51788b7fbuL),
        5_857_936L,
    ),
    ZHI_MANG_XING(
        "志莽行书",
        "ZhiMangXing-Regular.ttf",
        "https://raw.githubusercontent.com/google/fonts/main/" +
            "ofl/zhimangxing/ZhiMangXing-Regular.ttf",
        sha256Hex(0x644e0cae9b40f0b1uL, 0x0ab729a01bd32032uL, 0xe3973bac22be3dccuL, 0xae01bf6ae7fde969uL),
        4_063_532L,
    ),
    LONG_CANG(
        "龙藏体",
        "LongCang-Regular.ttf",
        "https://raw.githubusercontent.com/google/fonts/main/" +
            "ofl/longcang/LongCang-Regular.ttf",
        sha256Hex(0xe5bf2c3f24ef2327uL, 0xc6f136d8f73e2f9duL, 0xfdf44896fdbeb35auL, 0x9515f44777bb91bcuL),
        5_162_508L,
    ),
    ;

    /** 是否需要下载（系统字体不需要） */
    val downloadable: Boolean get() = downloadUrl != null

    companion object {
        fun fromName(name: String?): AppFont =
            entries.firstOrNull { it.name == name } ?: SYSTEM
    }
}

/** 歌词字体档位：默认跟随全局字体，也可单独选系统字体族或任一 [AppFont]。持久化存枚举名；
 * 读到不认识的名字回退 [DEFAULT]。 */
enum class LyricFontFamily(val label: String, val appFont: AppFont? = null) {
    DEFAULT("跟随全局"),
    SERIF("系统衬线"),
    MONOSPACE("系统等宽"),
    CURSIVE("系统手写"),
    LXGW_WENKAI("霞鹜文楷", AppFont.LXGW_WENKAI),
    NOTO_SERIF("思源宋体", AppFont.NOTO_SERIF),
    MA_SHAN_ZHENG("马善政毛笔", AppFont.MA_SHAN_ZHENG),
    ZHI_MANG_XING("志莽行书", AppFont.ZHI_MANG_XING),
    LONG_CANG("龙藏体", AppFont.LONG_CANG),
    ;

    companion object {
        fun fromName(name: String?): LyricFontFamily =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** 播放页封面形态：大图 / 黑胶（旋转唱片+唱针）/ 纯歌词（不显封面，歌词占满）。持久化存枚举名；
 * 不认识的名字回退 [LARGE]（与歌词字体同策略）。 */
enum class CoverStyle(val label: String) {
    LARGE("大图"),
    VINYL("黑胶"),
    LYRICS_ONLY("纯歌词"),
    ;

    /** 播放页点按切换的下一档（大图→黑胶→纯歌词→大图） */
    fun next(): CoverStyle = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromName(name: String?): CoverStyle =
            entries.firstOrNull { it.name == name } ?: LARGE
    }
}

/** 播放页频谱样式：同一份 FFT bins 的四种画法，数据源不变。 */
enum class SpectrumStyle(val label: String) {
    BARS("柱状"),
    RING("环形"),
    WAVE("波形"),
    PARTICLES("粒子"),
    ;

    companion object {
        fun fromName(name: String?): SpectrumStyle =
            entries.firstOrNull { it.name == name } ?: BARS
    }
}

/** 文字深浅模式。AUTO 是跟随背景图实际亮度（导入时采样），不是跟随系统深浅——用户明确不要跟随系统主题。 */
enum class TextMode(val label: String) {
    AUTO_BACKGROUND("随背景图"),
    DARK("深色文字"),
    LIGHT("浅色文字"),
    ;

    companion object {
        fun fromName(name: String?): TextMode =
            entries.firstOrNull { it.name == name } ?: AUTO_BACKGROUND
    }
}

/** 强调色来源（动态取色）：手动选色 / 随背景图主色 / 随当前封面主色。 */
enum class AccentMode(val label: String) {
    MANUAL("手动选色"),
    BACKGROUND("随背景图"),
    COVER("随当前封面"),
    ;

    companion object {
        fun fromName(name: String?): AccentMode =
            entries.firstOrNull { it.name == name } ?: MANUAL
    }
}

/** 歌词行种类：原词 / 翻译 / 罗马音。显示顺序由[ThemeSettings.lyricLineOrder
 * ] 决定（可拖拽排序），各自显隐仍由原词/译文/罗马音开关管辖——顺序表恒含三类不重不漏。 */
enum class LyricLineKind(val label: String) {
    ORIGINAL("原词"),
    TRANSLATION("翻译"),
    ROMA("罗马音"),
    ;

    companion object {
        fun fromName(name: String?): LyricLineKind =
            entries.firstOrNull { it.name == name } ?: ORIGINAL
    }
}

/** 假名注音（振假名）位置：关 / 注音在原词上方 / 下方。数据缺失时不编造注音。 */
enum class LyricFuriganaMode(val label: String) {
    OFF("关闭"),
    ABOVE("上方"),
    BELOW("下方"),
    ;

    companion object {
        fun fromName(name: String?): LyricFuriganaMode =
            entries.firstOrNull { it.name == name } ?: OFF
    }
}

/** 歌词居中偏移的百分比基准：按整屏高算，还是按歌词区域高算。 */
enum class LyricCenterBasis(val label: String) {
    SCREEN("基于屏幕"),
    LYRIC_AREA("基于歌词区域"),
    ;

    companion object {
        fun fromName(name: String?): LyricCenterBasis =
            entries.firstOrNull { it.name == name } ?: SCREEN
    }
}

/** 当前行居中的参照中心：应用窗口中心，还是歌词区域自身中心。 */
enum class LyricCenterReference(val label: String) {
    APP_WINDOW("应用窗口中心"),
    LYRIC_AREA("歌词区域中心"),
    ;

    companion object {
        fun fromName(name: String?): LyricCenterReference =
            entries.firstOrNull { it.name == name } ?: APP_WINDOW
    }
}

/** 歌词文字对齐（左/中/右，默认左与旧渲染一致；合唱第二声部恒右对齐不受此管）。 */
enum class LyricTextAlign(val label: String) {
    LEFT("左对齐"), CENTER("居中"), RIGHT("右对齐"), ;
    companion object {
        fun fromName(name: String?): LyricTextAlign =
            entries.firstOrNull { it.name == name } ?: LEFT
    }
}

/** 滚动歌词对齐规则：跟随文字对齐，或滚动时强制居中/左对齐。 */
enum class LyricScrollAlignRule(val label: String) {
    FOLLOW("跟随"), CENTER("居中"), LEFT("左对齐"), ;
    companion object {
        fun fromName(name: String?): LyricScrollAlignRule =
            entries.firstOrNull { it.name == name } ?: FOLLOW
    }
}

/** 迷你歌词单句切换动画。 */
enum class MiniLyricSwitchAnim(val label: String) {
    OFF("关"), FADE("淡入淡出"), SLIDE("上下滑动"), ;
    companion object {
        fun fromName(name: String?): MiniLyricSwitchAnim =
            entries.firstOrNull { it.name == name } ?: FADE
    }
}

/** 迷你歌词高度模式。 */
enum class MiniLyricHeightMode(val label: String) {
    AUTO("自适应"), MANUAL("手动"), ;
    companion object {
        fun fromName(name: String?): MiniLyricHeightMode =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/** 迷你歌词垂直对齐。 */
enum class MiniLyricVerticalAlign(val label: String) {
    TOP("顶部"), CENTER("居中"), BOTTOM("底部"), ;
    companion object {
        fun fromName(name: String?): MiniLyricVerticalAlign =
            entries.firstOrNull { it.name == name } ?: CENTER
    }
}

/** 迷你歌词独立参数组（与全屏歌词互不影响）；编解码为单行 key=value 串，
 * 备份/主题编解码只带一行，旧数据缺席即默认值。 */
data class MiniLyricSettings(
    val doubleTapToggleEnabled: Boolean = true,
    val furiganaMode: LyricFuriganaMode = LyricFuriganaMode.OFF,
    val backingMarkerEnabled: Boolean = false,
    val textAlign: LyricTextAlign = LyricTextAlign.LEFT,
    val mainFontSizeSp: Float = 20f,
    val auxFontSizeSp: Float = 17f,
    val lineSpacingDp: Float = 6f,
    val onlyCurrentLine: Boolean = true,
    val switchAnim: MiniLyricSwitchAnim = MiniLyricSwitchAnim.FADE,
    val heightMode: MiniLyricHeightMode = MiniLyricHeightMode.AUTO,
    val verticalAlign: MiniLyricVerticalAlign = MiniLyricVerticalAlign.CENTER,
    val currentLineHighlightEnabled: Boolean = true,
    val wordFeatherEnabled: Boolean = true,
    val wordFeatherWidthPercent: Float = 50f,
    val wordWaveEnabled: Boolean = false,
    val staggerScrollEnabled: Boolean = true,
    val scrollDurationMs: Int = 600,
    val staggerDelayMs: Int = 50,
    val depthBlurEnabled: Boolean = true,
    val depthBlurMaxDp: Float = 6f,
    val blurDistanceLines: Int = 4,
    val multiSelectClearEnabled: Boolean = true,
) {
    fun normalized(): MiniLyricSettings = copy(
        mainFontSizeSp = mainFontSizeSp.finiteOr(20f).coerceIn(12f, 32f),
        auxFontSizeSp = auxFontSizeSp.finiteOr(17f).coerceIn(10f, 28f),
        lineSpacingDp = lineSpacingDp.finiteOr(6f).coerceIn(0f, 24f),
        wordFeatherWidthPercent = wordFeatherWidthPercent
            .finiteOr(50f).coerceIn(0f, 100f),
        scrollDurationMs = scrollDurationMs.coerceIn(100, 1500),
        staggerDelayMs = staggerDelayMs.coerceIn(0, 200),
        depthBlurMaxDp = depthBlurMaxDp.finiteOr(6f).coerceIn(0f, 24f),
        blurDistanceLines = blurDistanceLines.coerceIn(1, 8),
    )

    fun encode(): String = normalized().let { m ->
        listOf(
            "doubleTap=${m.doubleTapToggleEnabled}",
            "furigana=${m.furiganaMode.name}",
            "backing=${m.backingMarkerEnabled}",
            "align=${m.textAlign.name}",
            "mainSp=${m.mainFontSizeSp}",
            "auxSp=${m.auxFontSizeSp}",
            "spacingDp=${m.lineSpacingDp}",
            "onlyCurrent=${m.onlyCurrentLine}",
            "switchAnim=${m.switchAnim.name}",
            "heightMode=${m.heightMode.name}",
            "vertical=${m.verticalAlign.name}",
            "highlight=${m.currentLineHighlightEnabled}",
            "feather=${m.wordFeatherEnabled}",
            "featherWidth=${m.wordFeatherWidthPercent}",
            "wave=${m.wordWaveEnabled}",
            "stagger=${m.staggerScrollEnabled}",
            "scrollMs=${m.scrollDurationMs}",
            "staggerMs=${m.staggerDelayMs}",
            "blur=${m.depthBlurEnabled}",
            "blurMaxDp=${m.depthBlurMaxDp}",
            "blurLines=${m.blurDistanceLines}",
            "multiClear=${m.multiSelectClearEnabled}",
        ).joinToString(";")
    }

    companion object {
        fun decode(raw: String?): MiniLyricSettings {
            var result = MiniLyricSettings()
            raw.orEmpty().split(';').forEach { part ->
                val eq = part.indexOf('=')
                val key = part.take(eq.coerceAtLeast(0)).trim()
                val value = part.drop(eq + 1).trim()
                result = when (key) {
                    "doubleTap" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(doubleTapToggleEnabled = it) } ?: result
                    "furigana" -> result.copy(
                        furiganaMode = LyricFuriganaMode.fromName(value),
                    )
                    "backing" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(backingMarkerEnabled = it) } ?: result
                    "align" -> result.copy(
                        textAlign = LyricTextAlign.fromName(value),
                    )
                    "mainSp" -> value.toFloatOrNull()
                        ?.let { result.copy(mainFontSizeSp = it) } ?: result
                    "auxSp" -> value.toFloatOrNull()
                        ?.let { result.copy(auxFontSizeSp = it) } ?: result
                    "spacingDp" -> value.toFloatOrNull()
                        ?.let { result.copy(lineSpacingDp = it) } ?: result
                    "onlyCurrent" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(onlyCurrentLine = it) } ?: result
                    "switchAnim" -> result.copy(
                        switchAnim = MiniLyricSwitchAnim.fromName(value),
                    )
                    "heightMode" -> result.copy(
                        heightMode = MiniLyricHeightMode.fromName(value),
                    )
                    "vertical" -> result.copy(
                        verticalAlign = MiniLyricVerticalAlign.fromName(value),
                    )
                    "highlight" -> value.toBooleanStrictOrNull()
                        ?.let {
                            result.copy(currentLineHighlightEnabled = it)
                        } ?: result
                    "feather" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(wordFeatherEnabled = it) } ?: result
                    "featherWidth" -> value.toFloatOrNull()
                        ?.let {
                            result.copy(wordFeatherWidthPercent = it)
                        } ?: result
                    "wave" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(wordWaveEnabled = it) } ?: result
                    "stagger" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(staggerScrollEnabled = it) } ?: result
                    "scrollMs" -> value.toIntOrNull()
                        ?.let { result.copy(scrollDurationMs = it) } ?: result
                    "staggerMs" -> value.toIntOrNull()
                        ?.let { result.copy(staggerDelayMs = it) } ?: result
                    "blur" -> value.toBooleanStrictOrNull()
                        ?.let { result.copy(depthBlurEnabled = it) } ?: result
                    "blurMaxDp" -> value.toFloatOrNull()
                        ?.let { result.copy(depthBlurMaxDp = it) } ?: result
                    "blurLines" -> value.toIntOrNull()
                        ?.let { result.copy(blurDistanceLines = it) } ?: result
                    "multiClear" -> value.toBooleanStrictOrNull()
                        ?.let {
                            result.copy(multiSelectClearEnabled = it)
                        } ?: result
                    else -> result
                }
            }
            return result.normalized()
        }
    }
}

/** 唯一一套主题配置，全部由用户自己调。没有预设主题、也不跟随系统：这里的默认值只是首次打开时的起始参数，
 * 不是供选择的「预设」。 */
data class ThemeSettings(
    /** 偏好 schema 版本，迁移时靠它判断旧数据怎么读 */
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    /** 背景图在 App 私有目录里的绝对路径；null = 不用图片，用强调色渐变底 */
    val backgroundImagePath: String? = null,
    /** 动态视频壁纸在 App 私有目录里的绝对路径；null = 不用视频（默认关）。与背景图二选一：设视频清图片、
     * 设图片清视频（导入侧保证），渲染侧视频优先。循环静音播放，耗电高于静态图，设置页如实标注。 */
    val backgroundVideoPath: String? = null,
    /** 视频首帧海报图路径：低电量/省电/后台/解码失败时静态兜底 + 亮度采样来源 */
    val backgroundVideoPosterPath: String? = null,
    /** 背景图模糊半径（dp），0 = 不模糊 */
    val blurRadiusDp: Float = DEFAULT_BLUR_DP,
    /** 背景遮罩不透明度。渲染时有下限 [MIN_SCRIM_ALPHA]：图再花哨，
     * 文字对比度也不能被用户滑杆滑没。 */
    val scrimAlpha: Float = DEFAULT_SCRIM_ALPHA,
    /** 玻璃卡片底色不透明度 */
    val glassAlpha: Float = DEFAULT_GLASS_ALPHA,
    /** 玻璃面背景模糊半径（dp），0 = 关真毛玻璃（只剩半透明底）。真模糊需 API 31+；24~30 渲染层加重玻璃底色补偿，
     * 不假装有模糊。 */
    val glassBlurRadiusDp: Float = DEFAULT_GLASS_BLUR_DP,
    /** 当前生效的强调色 ARGB（动态模式下由取色结果写入，手动模式下等于 [manualAccentArgb]） */
    val accentArgb: Int = DEFAULT_ACCENT_ARGB,
    /** 强调色来源：手动 / 随背景图 / 随当前封面 */
    val accentMode: AccentMode = AccentMode.MANUAL,
    /** 用户手动选的强调色：动态模式不覆盖它，切回手动即恢复 */
    val manualAccentArgb: Int = DEFAULT_ACCENT_ARGB,
    /** 背景图主色（导入时一次性提取缓存）；null = 无背景图或提取不到 */
    val backgroundAccentArgb: Int? = null,
    /** 文字深浅模式：默认随背景图亮度自动决定，用户可手动覆盖 */
    val textMode: TextMode = TextMode.AUTO_BACKGROUND,
    /** 手动偏好/无图回退：true = 深色文字（配浅色遮罩），false = 浅色文字。[textMode] 为手动档时与之同步；
     * AUTO 且无背景图亮度数据时用它。 */
    val darkText: Boolean = true, // 首开纯白：新用户深字白底，老用户存量值不变
    /** 全 App 字体（默认系统，用户在设置里选下载款） */
    val appFont: AppFont = AppFont.SYSTEM,
    /** 背景图亮度采样（导入/回填时计算，相对亮度 0..1）：mean 决定 AUTO 用深字还是浅字，
     * low/high（p10/p90）决定遮罩至少要压多厚才能盖住图里最暗/最亮的区域。null = 未采样。 */
    val backgroundLuminance: Float? = null,
    val backgroundLuminanceLow: Float? = null,
    val backgroundLuminanceHigh: Float? = null,
    /** 歌词动效开关（逐字平滑上色 / 行缩放 / 呼吸点等）；关掉只保留静态高亮与滚动 */
    val lyricAnimationEnabled: Boolean = true,
    /** 歌词动效强度 0..1：缩放幅度、呼吸幅度、过渡时长都按它缩放 */
    val lyricAnimationIntensity: Float = DEFAULT_LYRIC_INTENSITY,
    /** 歌词景深模糊开关：当前行清晰，非当前行按行距逐级模糊（相机对焦感）。受 [
     * lyricAnimationEnabled] 总开关管辖——总开关关掉时模糊也关。真模糊需要 API 31+，低版本渲染层用透明度+缩放补偿。 */
    val lyricDepthBlurEnabled: Boolean = true,
    /** 景深模糊最大半径（dp），远行封顶值；0 = 等同关闭 */
    val lyricDepthBlurMaxDp: Float = DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP,
    /** 景深模糊随行距的衰减强度 0.1..1（默认 0.45）：以 Apple Music 式分档梯度为基准缩放，
     * 越大邻行糊得越快。 */
    val lyricDepthBlurFalloff: Float = DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF,
    /** 歌词字体档位（系统字体族）；沉浸歌词 / 歌词窗 / 桌面歌词 / 歌词海报共用 */
    val lyricFontFamily: LyricFontFamily = LyricFontFamily.DEFAULT,
    /** 歌词基准字号（sp）：沉浸歌词当前行用它，歌词窗当前行用它减 2sp，其余行（非当前 / 译文 / 音译）按比例派生，
     * 保持层级不乱。 */
    val lyricFontSizeSp: Float = DEFAULT_LYRIC_FONT_SIZE_SP,
    /** 歌词行距倍率：行高 = 字号 × 倍率，行间间距也按它缩放 */
    val lyricLineSpacing: Float = DEFAULT_LYRIC_LINE_SPACING,
    /** 播放页封面形态（大图/黑胶/纯歌词），设置页与播放页都能切 */
    val coverStyle: CoverStyle = CoverStyle.LARGE,
    /** 播放页频谱样式（柱状/环形/波形/粒子） */
    val spectrumStyle: SpectrumStyle = SpectrumStyle.BARS,
    /** 节拍同步可视化：onset 脉冲驱动频谱缩放/呼吸（四种样式共用）。默认开；关掉后频谱只随 FFT bins 动，
     * 脉冲流不再影响画面（BPM/调性分析不受影响）。 */
    val beatPulseEnabled: Boolean = true,
    /** 背景图焦点（0..1，相对图片）：裁切时尽量把焦点留在画面内。0.5/0.5 = 居中裁切（旧行为）；
     * 换新图时重置回中心。 */
    val backgroundFocusX: Float = DEFAULT_BACKGROUND_FOCUS,
    val backgroundFocusY: Float = DEFAULT_BACKGROUND_FOCUS,
    /** 背景图额外缩放 1..3：1 = 刚好铺满裁切，越大裁得越紧、焦点越能对准主体 */
    val backgroundZoom: Float = DEFAULT_BACKGROUND_ZOOM,
    /** 背景动态漂移：播放中背景缓慢平移（呼吸感）。暂停播放 / App 退后台 / 系统省电模式时自动停；默认关（省电优先，
     * 用户主动开）。 */
    val backgroundDriftEnabled: Boolean = false,
    /** 迷你播放器当前歌词行：标题下方小字实时显示当前行，无歌词/间奏/加载失败时回退歌手名（槽位恒高，开关不改变底栏高度）。默认开；
     * 关掉后第二行恒显歌手名。 */
    val miniPlayerLyricEnabled: Boolean = true,
    /** 歌词译文显示开关：关掉后播放页/沉浸歌词/桌面歌词都不再显示译文（桌面歌词第二行回退下一行）。译文本身来自歌词源，
     * 缺译文的行本来就不显示——开关只管「有译文时显不显」，不编造译文。默认开。 */
    val lyricTranslationEnabled: Boolean = true,
    /** 歌词音译（罗马音）显示开关，口径同 [lyricTranslationEnabled]。默认开。 */
    val lyricRomaEnabled: Boolean = true,
    /** 汉字拼音注音开关：本地拼音表逐字注音（多音字取常用音、表外字不注）。默认关——注音行会加高每行版式，只给需要的人开；
     * 表按需加载。 */
    val lyricPinyinEnabled: Boolean = false,
    /** 合唱双色开关：双人对唱按声部分色 + 左右对齐。判定依据见 DuetLyrics（歌词标记优先、双人歌手交替推测），
     * 识别不出双人时不上色。默认关。 */
    val lyricDuetEnabled: Boolean = false,
    /** 播放页透出动态视频壁纸：开（默认）时播放页流体底不铺不透明底色，根布局的视频层直接透出来（只留轻纱+淡光斑保可读性）；
     * 关时播放页恢复封面取色流体底，视频只在其它页面显示。没设视频壁纸时本开关不产生任何效果。 */
    val playerVideoWallpaperEnabled: Boolean = true,
    /** 原词显示开关：关掉后只剩译文/罗马音行（都关时渲染层须兜底不留空白）。默认开。 */
    val lyricOriginalEnabled: Boolean = true,
    /** 原词/翻译/罗马音的上下顺序（拖拽排序结果）。[normalized] 保证去重且补齐缺失种类，
     * 恒为三类的一个排列。 */
    val lyricLineOrder: List<LyricLineKind> = LyricLineKind.entries,
    /** 歌词双击切换播放/暂停开关。默认开。 */
    val lyricDoubleTapToggleEnabled: Boolean = true,
    /** 假名注音位置（关/上方/下方）；注音来源见 LyricAnnotations，缺数据不显示。 */
    val lyricFuriganaMode: LyricFuriganaMode = LyricFuriganaMode.OFF,
    /** 助唱/合唱段标记开关：识别出的助唱段以弱化样式区分。默认关。 */
    val lyricBackingMarkerEnabled: Boolean = false,
    /** 居中偏移百分比的基准（屏幕/歌词区域） */
    val lyricCenterBasis: LyricCenterBasis = LyricCenterBasis.SCREEN,
    /** 当前行居中的参照中心（应用窗口/歌词区域） */
    val lyricCenterReference: LyricCenterReference = LyricCenterReference.APP_WINDOW,
    /** 居中偏移（基准高度的百分比，-50..50；正=当前行下移，0=正中） */
    val lyricCenterOffsetPercent: Float = DEFAULT_LYRIC_CENTER_OFFSET_PERCENT,
    /** 逐字上色羽化开关：字与字之间的点亮过渡带渐变带。默认开。 */
    val lyricWordFeatherEnabled: Boolean = true,
    /** 羽化宽度（百分比 0..100）：越大点亮边缘越柔，0=硬边。 */
    val lyricWordFeatherWidthPercent: Float = DEFAULT_LYRIC_WORD_FEATHER_WIDTH_PERCENT,
    /** 逐字波浪开关：当前行字符随进度起伏。默认关。 */
    val lyricWordWaveEnabled: Boolean = false,
    /** 错落滚动开关：切行时各行依次错开时序滚动而非整列同步。默认开。 */
    val lyricStaggerScrollEnabled: Boolean = true,
    /** 歌词滚动动画时长（ms，100..1500） */
    val lyricScrollDurationMs: Int = DEFAULT_LYRIC_SCROLL_DURATION_MS,
    /** 错落滚动的逐行延迟（ms，0..200）；错落关时不生效 */
    val lyricStaggerDelayMs: Int = DEFAULT_LYRIC_STAGGER_DELAY_MS,
    /** 景深模糊达到最大半径的行距（1..8）；距离达到它即封顶，梯度平滑铺满 */
    val lyricBlurDistanceLines: Int = DEFAULT_LYRIC_BLUR_DISTANCE_LINES,
    /** 浏览歌词时清除模糊/高亮（手指划动找词时全行清晰）。默认开。 */
    val lyricBrowseClearEnabled: Boolean = true,
    /** 逐字已唱颜色 ARGB（用户自主调色）；null = 跟随强调色（旧行为）。选了就按选色原样渲染，
     * 不做对比度修正——自主调色不许被偷偷改色，可读性由设置页即时预览让用户自己判断。 */
    val lyricSungColorArgb: Int? = null,
    /** 逐字未唱颜色 ARGB；null = 跟随正文色弱化（旧行为）。选了同样原样渲染（不叠弱化 alpha），
     * 想淡就自己选淡色。 */
    val lyricUnsungColorArgb: Int? = null,
    /** 歌词文字对齐（默认左，与旧渲染一致） */
    val lyricTextAlign: LyricTextAlign = LyricTextAlign.LEFT,
    /** 滚动歌词对齐规则（默认跟随文字对齐） */
    val lyricScrollAlignRule: LyricScrollAlignRule = LyricScrollAlignRule.FOLLOW,
    /** 歌词页行间距 dp（默认 8，与旧行上下 4dp 内边距等效） */
    val lyricLineSpacingDp: Float = DEFAULT_LYRIC_LINE_SPACING_DP,
    /** 完整歌词当前行背景高亮（默认关：逐字上色不带框的旧口径，需要再开） */
    val lyricCurrentLineHighlightEnabled: Boolean = false,
    /** 全局歌词时间偏移 ms（与单曲校准叠加；正=歌词提前显示） */
    val lyricGlobalOffsetMs: Int = 0,
    /** 迷你歌词独立参数组 */
    val miniLyric: MiniLyricSettings = MiniLyricSettings(),
    /** 动态壁纸总开关（关=停解码露首帧/静态图，文件保留不删） */
    val dynamicWallpaperEnabled: Boolean = true,
    /** 动态壁纸省电降级（省电模式/低电量暂停动态） */
    val dynamicWallpaperPowerSaveEnabled: Boolean = true,
    /** 动态壁纸掉帧自动降级（持续掉帧降档直至静态首帧） */
    val dynamicWallpaperJankDegradeEnabled: Boolean = true,
) {
    /** 实际生效的文字深浅——全 App 唯一判定处，页面不许自己猜。AUTO 时按背景图平均亮度与深/浅文字的对比
     * 度分界（黑白字对比度相等处 L≈0.179）决定；无采样回退手动偏好。 */
    val effectiveDarkText: Boolean
        get() = when (textMode) {
            TextMode.DARK -> true
            TextMode.LIGHT -> false
            TextMode.AUTO_BACKGROUND ->
                backgroundLuminance?.let { it > LUMINANCE_TEXT_THRESHOLD } ?: darkText
        }

    /** 为保证文字可读，遮罩至少需要的 alpha（0 = 不需要额外遮罩）。拿图里对文字最不利的分区亮度算：深字怕暗区（p10）、
     * 浅字怕亮区（p90），解出把该分区压到目标亮度所需的遮罩厚度。 */
    fun requiredScrimAlpha(): Float {
        val worst = listOf(backgroundLuminanceHigh, backgroundLuminanceLow)[effectiveDarkText.asBit()]
            ?: return 0f
        // 深字白色遮罩抬暗区，浅字黑色遮罩压亮区；lambda 表选只算选中分支
        return listOf(
            { ((worst - TARGET_DARK_LUMINANCE) / worst.coerceAtLeast(0.001f)).coerceIn(0f, MAX_REQUIRED_SCRIM_ALPHA) },
            { ((TARGET_LIGHT_LUMINANCE - worst) / (1f - worst)).coerceIn(0f, MAX_REQUIRED_SCRIM_ALPHA) },
        )[effectiveDarkText.asBit()]()
    }

    /** 把所有数值钳进合法范围；读旧数据 / 外部输入后必过一遍 */
    fun normalized(): ThemeSettings = copy(
        schemaVersion = CURRENT_SCHEMA_VERSION,
        backgroundImagePath = backgroundImagePath?.takeIf { it.isNotBlank() },
        backgroundVideoPath = backgroundVideoPath?.takeIf { it.isNotBlank() },
        backgroundVideoPosterPath = backgroundVideoPosterPath?.takeIf { it.isNotBlank() },
        blurRadiusDp = blurRadiusDp.finiteOr(DEFAULT_BLUR_DP).coerceIn(0f, MAX_BLUR_DP),
        scrimAlpha = scrimAlpha.finiteOr(DEFAULT_SCRIM_ALPHA)
            .coerceIn(MIN_SCRIM_ALPHA, MAX_SCRIM_ALPHA),
        glassAlpha = glassAlpha.finiteOr(DEFAULT_GLASS_ALPHA)
            .coerceIn(MIN_GLASS_ALPHA, MAX_GLASS_ALPHA),
        glassBlurRadiusDp = glassBlurRadiusDp.finiteOr(DEFAULT_GLASS_BLUR_DP)
            .coerceIn(0f, MAX_GLASS_BLUR_DP),
        // 强调色强制不透明，半透明强调色在各种底上都不可控
        accentArgb = accentArgb or ALPHA_OPAQUE,
        manualAccentArgb = manualAccentArgb or ALPHA_OPAQUE,
        backgroundAccentArgb = backgroundAccentArgb?.let { it or ALPHA_OPAQUE },
        lyricAnimationIntensity = lyricAnimationIntensity
            .finiteOr(DEFAULT_LYRIC_INTENSITY).coerceIn(0f, 1f),
        lyricDepthBlurMaxDp = lyricDepthBlurMaxDp
            .finiteOr(DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP)
            .coerceIn(0f, MAX_LYRIC_DEPTH_BLUR_DP),
        lyricDepthBlurFalloff = lyricDepthBlurFalloff
            .finiteOr(DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF)
            .coerceIn(MIN_LYRIC_DEPTH_BLUR_FALLOFF, 1f),
        lyricFontSizeSp = lyricFontSizeSp
            .finiteOr(DEFAULT_LYRIC_FONT_SIZE_SP)
            .coerceIn(MIN_LYRIC_FONT_SIZE_SP, MAX_LYRIC_FONT_SIZE_SP),
        lyricLineSpacing = lyricLineSpacing
            .finiteOr(DEFAULT_LYRIC_LINE_SPACING)
            .coerceIn(MIN_LYRIC_LINE_SPACING, MAX_LYRIC_LINE_SPACING),
        backgroundFocusX = backgroundFocusX
            .finiteOr(DEFAULT_BACKGROUND_FOCUS).coerceIn(0f, 1f),
        backgroundFocusY = backgroundFocusY
            .finiteOr(DEFAULT_BACKGROUND_FOCUS).coerceIn(0f, 1f),
        backgroundZoom = backgroundZoom
            .finiteOr(DEFAULT_BACKGROUND_ZOOM)
            .coerceIn(MIN_BACKGROUND_ZOOM, MAX_BACKGROUND_ZOOM),
        backgroundLuminance = backgroundLuminance?.finiteOrNull()?.coerceIn(0f, 1f),
        backgroundLuminanceLow = backgroundLuminanceLow?.finiteOrNull()?.coerceIn(0f, 1f),
        backgroundLuminanceHigh = backgroundLuminanceHigh?.finiteOrNull()?.coerceIn(0f, 1f),
        // 顺序表去重保序、缺失种类按默认序补到末尾：恒为三类的一个排列
        lyricLineOrder = lyricLineOrder.distinct() +
            LyricLineKind.entries.filterNot { it in lyricLineOrder },
        lyricCenterOffsetPercent = lyricCenterOffsetPercent
            .finiteOr(DEFAULT_LYRIC_CENTER_OFFSET_PERCENT)
            .coerceIn(MIN_LYRIC_CENTER_OFFSET_PERCENT, MAX_LYRIC_CENTER_OFFSET_PERCENT),
        lyricWordFeatherWidthPercent = lyricWordFeatherWidthPercent
            .finiteOr(DEFAULT_LYRIC_WORD_FEATHER_WIDTH_PERCENT)
            .coerceIn(0f, MAX_LYRIC_WORD_FEATHER_WIDTH_PERCENT),
        lyricScrollDurationMs = lyricScrollDurationMs
            .coerceIn(MIN_LYRIC_SCROLL_DURATION_MS, MAX_LYRIC_SCROLL_DURATION_MS),
        lyricStaggerDelayMs = lyricStaggerDelayMs
            .coerceIn(0, MAX_LYRIC_STAGGER_DELAY_MS),
        lyricBlurDistanceLines = lyricBlurDistanceLines
            .coerceIn(MIN_LYRIC_BLUR_DISTANCE_LINES, MAX_LYRIC_BLUR_DISTANCE_LINES),
        // 逐字两色强制不透明，口径同强调色
        lyricSungColorArgb = lyricSungColorArgb?.let { it or ALPHA_OPAQUE },
        lyricUnsungColorArgb = lyricUnsungColorArgb?.let { it or ALPHA_OPAQUE },
        lyricLineSpacingDp = lyricLineSpacingDp
            .finiteOr(DEFAULT_LYRIC_LINE_SPACING_DP).coerceIn(0f, 32f),
        lyricGlobalOffsetMs = lyricGlobalOffsetMs
            .coerceIn(-MAX_LYRIC_GLOBAL_OFFSET_MS, MAX_LYRIC_GLOBAL_OFFSET_MS),
        miniLyric = miniLyric.normalized(),
    )

    companion object {
        // v2：新增歌词景深模糊三字段（旧数据缺字段时回退起始参数） v3：新增歌词字体 / 字号 / 行距三字段（同上，
        // 缺字段回退起始参数） v4：新增玻璃面背景模糊半径（真毛玻璃，缺字段回退起始参数） v5；三项一次性回正到屏幕正中心。
        const val CURRENT_SCHEMA_VERSION = 15

        const val DEFAULT_BLUR_DP = 18f
        const val MAX_BLUR_DP = 40f

        const val DEFAULT_SCRIM_ALPHA = 0.45f

        /** 遮罩下限：低于这个值，任意背景图上文字对比度都兜不住 */
        const val MIN_SCRIM_ALPHA = 0.30f
        const val MAX_SCRIM_ALPHA = 0.85f

        /** 可读性兜底遮罩的上限，与用户滑杆上限 [MAX_SCRIM_ALPHA] 分开：滑杆上限是「别把图盖没」的审美约束，
         * 兜底是对比度保证，两者混用会让极端分区（p90=0.85 需 0.882）盖不住。 */
        const val MAX_REQUIRED_SCRIM_ALPHA = 0.90f

        /** 深/浅文字分界亮度：黑字与白字对该亮度底的对比度相等处 */
        const val LUMINANCE_TEXT_THRESHOLD = 0.179f

        /** 深字模式下暗区被白色遮罩抬到的目标亮度（对深字对比度 ≈5:1） */
        const val TARGET_LIGHT_LUMINANCE = 0.35f

        /** 浅字模式下亮区被黑色遮罩压到的目标亮度（对浅字对比度 ≈6:1） */
        const val TARGET_DARK_LUMINANCE = 0.10f

        const val DEFAULT_GLASS_ALPHA = 0.38f
        const val MIN_GLASS_ALPHA = 0.30f
        const val MAX_GLASS_ALPHA = 0.65f

        /** 玻璃模糊起始半径：卡片后背景糊成景深、又不至于看不出图 */
        const val DEFAULT_GLASS_BLUR_DP = 20f
        const val MAX_GLASS_BLUR_DP = 40f

        const val DEFAULT_LYRIC_INTENSITY = 1f

        /** 景深模糊起始最大半径：邻行轻糊、远行重糊，对齐参考效果的量级 */
        const val DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP = 10f
        const val MAX_LYRIC_DEPTH_BLUR_DP = 24f

        const val DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF = 0.45f
        const val MIN_LYRIC_DEPTH_BLUR_FALLOFF = 0.1f

        /** 歌词基准字号起始值：与此前沉浸歌词写死的 19sp 一致，升级不跳版式 */
        const val DEFAULT_LYRIC_FONT_SIZE_SP = 19f
        const val MIN_LYRIC_FONT_SIZE_SP = 14f
        const val MAX_LYRIC_FONT_SIZE_SP = 30f

        /** 行距倍率起始值 ≈ 此前 28sp 行高 / 19sp 字号 */
        const val DEFAULT_LYRIC_LINE_SPACING = 1.45f
        const val MIN_LYRIC_LINE_SPACING = 1.0f
        const val MAX_LYRIC_LINE_SPACING = 2.0f

        /** 背景焦点起始值：正中心 = 旧的居中裁切 */
        const val DEFAULT_BACKGROUND_FOCUS = 0.5f

        const val DEFAULT_BACKGROUND_ZOOM = 1f
        const val MIN_BACKGROUND_ZOOM = 1f

        /** 缩放上限：再大背景图糊成色块且焦点平移余量过大 */
        const val MAX_BACKGROUND_ZOOM = 3f

        /** 居中偏移起始值：0 = 当前行正对参照中心 */
        const val DEFAULT_LYRIC_CENTER_OFFSET_PERCENT = 0f
        const val MIN_LYRIC_CENTER_OFFSET_PERCENT = -50f
        const val MAX_LYRIC_CENTER_OFFSET_PERCENT = 50f

        /** 羽化宽度起始值：半宽渐变带，边缘柔而不糊 */
        const val DEFAULT_LYRIC_WORD_FEATHER_WIDTH_PERCENT = 50f
        const val MAX_LYRIC_WORD_FEATHER_WIDTH_PERCENT = 100f

        const val DEFAULT_LYRIC_SCROLL_DURATION_MS = 600
        const val MIN_LYRIC_SCROLL_DURATION_MS = 100
        const val MAX_LYRIC_SCROLL_DURATION_MS = 1_500

        const val DEFAULT_LYRIC_STAGGER_DELAY_MS = 50
        const val MAX_LYRIC_STAGGER_DELAY_MS = 200

        /** 模糊封顶行距起始值：与此前写死的 d>=4 封顶一致，升级不跳梯度 */
        const val DEFAULT_LYRIC_LINE_SPACING_DP = 8f
        const val MAX_LYRIC_GLOBAL_OFFSET_MS = 5_000

        const val DEFAULT_LYRIC_BLUR_DISTANCE_LINES = 4
        const val MIN_LYRIC_BLUR_DISTANCE_LINES = 1
        const val MAX_LYRIC_BLUR_DISTANCE_LINES = 8

        /** 起始强调色（墨蓝），只是初始值，用户可改 */
        const val DEFAULT_ACCENT_ARGB: Int = 0xFF3D5A80.toInt()

        private const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
    }
}

