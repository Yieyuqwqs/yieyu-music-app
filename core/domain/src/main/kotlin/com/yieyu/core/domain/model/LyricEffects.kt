package com.yieyu.core.domain.model

/**
 * 歌词动效值对象：三面（沉浸歌词 / 播放页歌词窗 / 迷你条）与
 * 桌面歌词羽化共用的唯一派生口径。
 *
 * 此前每个歌词面各读一份 ThemeSettings.lyric* 原始字段、各自
 * 组合总开关门控：迷你条漏了羽化与用户选色，桌面歌词自创逐字
 * 硬切，同一开关三面三种行为。现在原始字段只在
 * [ThemeSettings.lyricEffects] 一处派生成生效值，渲染层只读
 * 本对象；不新增存储键（锚点口径 lyricAnchorBasis 除外，
 * schema v15 演进），旧备份零迁移可读。
 *
 * 门控口径与既有行为一致，不借收口偷偷改行为：
 * - 景深模糊 / 波浪 / 交错级联随动效总开关；
 * - 羽化与浏览清晰不随总开关（静态高亮也要柔边、找词也要清晰）；
 * - [staggerEnabled] 保留原始开关给锚点列（是否动画由
 *   [animationEnabled] 在列内判定），[rippleEnabled] 是缩放/
 *   透明度/对焦级联的生效值。
 * 桌面歌词颜色存储独立（DesktopLyricSettings），不读这里的
 * 逐字两色，只共用羽化数学与 [featherFraction]。
 */
data class LyricEffects(
    /** 动效总开关（滚动动画/缩放/呼吸点） */
    val animationEnabled: Boolean,
    /** 动效强度 0..1 */
    val intensity: Float,
    /** 景深模糊生效值：总开关 && 模糊开关 */
    val depthBlurEnabled: Boolean,
    /** 景深模糊最大半径（dp） */
    val depthBlurMaxDp: Float,
    /** 景深模糊衰减强度 0.1..1 */
    val depthBlurFalloff: Float,
    /** 模糊达到最大半径的行距 */
    val blurDistanceLines: Int,
    /** 浏览时清除模糊（不随总开关） */
    val browseClearEnabled: Boolean,
    /** 逐字羽化生效宽度 0..1；0 = 硬边（羽化关或宽度 0） */
    val featherFraction: Float,
    /** 逐字波浪生效值：总开关 && 波浪开关；只改 translationY 不改行高 */
    val waveEnabled: Boolean,
    /** 交错滚动原始开关（锚点列用） */
    val staggerEnabled: Boolean,
    /** 级联延迟生效值：总开关 && 交错开关（缩放/透明度/对焦用） */
    val rippleEnabled: Boolean,
    /** 交错逐行延迟（ms） */
    val staggerDelayMs: Int,
    /** 滚动动画时长（ms） */
    val scrollDurationMs: Int,
    /** 用户选的已唱颜色 ARGB；null = 跟随各面默认色 */
    val sungColorArgb: Int?,
    /** 用户选的未唱颜色 ARGB；null = 跟随各面默认弱化色 */
    val unsungColorArgb: Int?,
    /** 锚点落点口径：原文行中心（默认）/ 整块中心 */
    val anchorBasis: LyricAnchorBasis,
)

/**
 * 唯一派生处。字段在落盘时已 normalized，这里只做门控组合与
 * 羽化百分比换算，不整表复制钳制（桌面歌词逐 tick 调用也要便宜）。
 */
fun ThemeSettings.lyricEffects(): LyricEffects = LyricEffects(
    animationEnabled = lyricAnimationEnabled,
    intensity = lyricAnimationIntensity.coerceIn(0f, 1f),
    depthBlurEnabled = lyricAnimationEnabled && lyricDepthBlurEnabled,
    depthBlurMaxDp = lyricDepthBlurMaxDp.coerceAtLeast(0f),
    depthBlurFalloff = lyricDepthBlurFalloff,
    blurDistanceLines = lyricBlurDistanceLines.coerceAtLeast(1),
    browseClearEnabled = lyricBrowseClearEnabled,
    featherFraction = when {
        lyricWordFeatherEnabled ->
            (lyricWordFeatherWidthPercent / 100f).coerceIn(0f, 1f)
        else -> 0f
    },
    waveEnabled = lyricAnimationEnabled && lyricWordWaveEnabled,
    staggerEnabled = lyricStaggerScrollEnabled,
    rippleEnabled = lyricAnimationEnabled && lyricStaggerScrollEnabled,
    staggerDelayMs = lyricStaggerDelayMs.coerceAtLeast(0),
    scrollDurationMs = lyricScrollDurationMs.coerceAtLeast(0),
    sungColorArgb = lyricSungColorArgb,
    unsungColorArgb = lyricUnsungColorArgb,
    anchorBasis = lyricAnchorBasis,
)
