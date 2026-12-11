package com.yieyu.core.domain.model

/**
 * 歌词字体档位：只用系统自带字体族，不下载字体文件。
 * 持久化存枚举名；读到不认识的名字（新版本加的档位被旧版本读）回退 [DEFAULT]。
 * Compose / Typeface 的映射在 core/ui（domain 不碰 Android 类型）。
 */
enum class LyricFontFamily(val label: String) {
    DEFAULT("默认"),
    SERIF("衬线"),
    MONOSPACE("等宽"),
    CURSIVE("手写"),
    ;

    companion object {
        fun fromName(name: String?): LyricFontFamily =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * 播放页封面形态：大图 / 黑胶（旋转唱片+唱针）/ 纯歌词（不显封面，歌词占满）。
 * 持久化存枚举名；不认识的名字回退 [LARGE]（与歌词字体同策略）。
 */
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

/**
 * 唯一一套主题配置，全部由用户自己调。
 *
 * 没有预设主题、也不跟随系统：这里的默认值只是首次打开时的起始参数，
 * 不是供选择的「预设」。用户改的每一项（背景图 / 模糊 / 暗化 / 玻璃透明度 /
 * 强调色 / 深浅文字）都落在这一个模型里持久化。
 */
data class ThemeSettings(
    /** 偏好 schema 版本，迁移时靠它判断旧数据怎么读 */
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    /** 背景图在 App 私有目录里的绝对路径；null = 不用图片，用强调色渐变底 */
    val backgroundImagePath: String? = null,
    /** 背景图模糊半径（dp），0 = 不模糊 */
    val blurRadiusDp: Float = DEFAULT_BLUR_DP,
    /**
     * 背景遮罩不透明度。渲染时有下限 [MIN_SCRIM_ALPHA]：
     * 图再花哨，文字对比度也不能被用户滑杆滑没。
     */
    val scrimAlpha: Float = DEFAULT_SCRIM_ALPHA,
    /** 玻璃卡片底色不透明度 */
    val glassAlpha: Float = DEFAULT_GLASS_ALPHA,
    /**
     * 玻璃面背景模糊半径（dp），0 = 关真毛玻璃（只剩半透明底）。
     * 真模糊需 API 31+；24~30 渲染层加重玻璃底色补偿，不假装有模糊。
     */
    val glassBlurRadiusDp: Float = DEFAULT_GLASS_BLUR_DP,
    /** 强调色 ARGB */
    val accentArgb: Int = DEFAULT_ACCENT_ARGB,
    /** true = 深色文字（配浅色遮罩），false = 浅色文字（配深色遮罩） */
    val darkText: Boolean = false,
    /** 歌词动效开关（逐字平滑上色 / 行缩放 / 呼吸点等）；关掉只保留静态高亮与滚动 */
    val lyricAnimationEnabled: Boolean = true,
    /** 歌词动效强度 0..1：缩放幅度、呼吸幅度、过渡时长都按它缩放 */
    val lyricAnimationIntensity: Float = DEFAULT_LYRIC_INTENSITY,
    /**
     * 歌词景深模糊开关：当前行清晰，非当前行按行距逐级模糊（相机对焦感）。
     * 受 [lyricAnimationEnabled] 总开关管辖——总开关关掉时模糊也关。
     * 真模糊需要 API 31+，低版本渲染层用透明度+缩放补偿。
     */
    val lyricDepthBlurEnabled: Boolean = true,
    /** 景深模糊最大半径（dp），远行封顶值；0 = 等同关闭 */
    val lyricDepthBlurMaxDp: Float = DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP,
    /**
     * 景深模糊随行距的衰减强度 0.1..1（默认 0.45）：
     * 以 Apple Music 式分档梯度为基准缩放，越大邻行糊得越快。
     */
    val lyricDepthBlurFalloff: Float = DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF,
    /** 歌词字体档位（系统字体族）；沉浸歌词 / 歌词窗 / 桌面歌词 / 歌词海报共用 */
    val lyricFontFamily: LyricFontFamily = LyricFontFamily.DEFAULT,
    /**
     * 歌词基准字号（sp）：沉浸歌词当前行用它，歌词窗当前行用它减 2sp，
     * 其余行（非当前 / 译文 / 音译）按比例派生，保持层级不乱。
     */
    val lyricFontSizeSp: Float = DEFAULT_LYRIC_FONT_SIZE_SP,
    /** 歌词行距倍率：行高 = 字号 × 倍率，行间间距也按它缩放 */
    val lyricLineSpacing: Float = DEFAULT_LYRIC_LINE_SPACING,
    /** 播放页封面形态（大图/黑胶/纯歌词），设置页与播放页都能切 */
    val coverStyle: CoverStyle = CoverStyle.LARGE,
    /** 播放页频谱样式（柱状/环形/波形/粒子） */
    val spectrumStyle: SpectrumStyle = SpectrumStyle.BARS,
    /**
     * 背景图焦点（0..1，相对图片）：裁切时尽量把焦点留在画面内。
     * 0.5/0.5 = 居中裁切（旧行为）；换新图时重置回中心。
     */
    val backgroundFocusX: Float = DEFAULT_BACKGROUND_FOCUS,
    val backgroundFocusY: Float = DEFAULT_BACKGROUND_FOCUS,
    /** 背景图额外缩放 1..3：1 = 刚好铺满裁切，越大裁得越紧、焦点越能对准主体 */
    val backgroundZoom: Float = DEFAULT_BACKGROUND_ZOOM,
    /**
     * 背景动态漂移：播放中背景缓慢平移（呼吸感）。
     * 暂停播放 / App 退后台 / 系统省电模式时自动停；默认关（省电优先，用户主动开）。
     */
    val backgroundDriftEnabled: Boolean = false,
) {
    /** 把所有数值钳进合法范围；读旧数据 / 外部输入后必过一遍 */
    fun normalized(): ThemeSettings = copy(
        schemaVersion = CURRENT_SCHEMA_VERSION,
        backgroundImagePath = backgroundImagePath?.takeIf { it.isNotBlank() },
        blurRadiusDp = blurRadiusDp.finiteOr(DEFAULT_BLUR_DP).coerceIn(0f, MAX_BLUR_DP),
        scrimAlpha = scrimAlpha.finiteOr(DEFAULT_SCRIM_ALPHA)
            .coerceIn(MIN_SCRIM_ALPHA, MAX_SCRIM_ALPHA),
        glassAlpha = glassAlpha.finiteOr(DEFAULT_GLASS_ALPHA)
            .coerceIn(MIN_GLASS_ALPHA, MAX_GLASS_ALPHA),
        glassBlurRadiusDp = glassBlurRadiusDp.finiteOr(DEFAULT_GLASS_BLUR_DP)
            .coerceIn(0f, MAX_GLASS_BLUR_DP),
        // 强调色强制不透明，半透明强调色在各种底上都不可控
        accentArgb = accentArgb or ALPHA_OPAQUE,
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
    )

    companion object {
        // v2：新增歌词景深模糊三字段（旧数据缺字段时回退起始参数）
        // v3：新增歌词字体 / 字号 / 行距三字段（同上，缺字段回退起始参数）
        // v4：新增玻璃面背景模糊半径（真毛玻璃，缺字段回退起始参数）
        // v5：新增封面形态 / 频谱样式 / 背景焦点+缩放+漂移（同上）
        const val CURRENT_SCHEMA_VERSION = 5

        const val DEFAULT_BLUR_DP = 18f
        const val MAX_BLUR_DP = 40f

        const val DEFAULT_SCRIM_ALPHA = 0.45f

        /** 遮罩下限：低于这个值，任意背景图上文字对比度都兜不住 */
        const val MIN_SCRIM_ALPHA = 0.30f
        const val MAX_SCRIM_ALPHA = 0.85f

        const val DEFAULT_GLASS_ALPHA = 0.22f
        const val MIN_GLASS_ALPHA = 0.05f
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

        /** 起始强调色（墨蓝），只是初始值，用户可改 */
        const val DEFAULT_ACCENT_ARGB: Int = 0xFF3D5A80.toInt()

        private const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
    }
}

private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback
