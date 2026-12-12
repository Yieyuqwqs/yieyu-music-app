package com.yieyu.core.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.Contrast

/**
 * 设计令牌：颜色 / 圆角 / 间距的唯一出处。
 *
 * 颜色全部由用户那一套 [ThemeSettings] 派生（没有预设主题）：
 * 强调色过对比度修正、玻璃色随深浅文字模式翻面、遮罩有下限。
 * 页面只读令牌，不再随手写裸色值和裸 dp。
 */
data class YieYuTokens(
    val settings: ThemeSettings,
    /** 过对比度修正后的强调色 */
    val accent: Color,
    val onAccent: Color,
    /** 无背景图时的底色 / 有图时图片加载前的底色 */
    val backgroundBase: Color,
    val onBackground: Color,
    val onBackgroundVariant: Color,
    /** 玻璃卡底色（不含 alpha，alpha 用 [glassAlpha]） */
    val glassTint: Color,
    val glassBorder: Color,
    val onGlass: Color,
    val onGlassVariant: Color,
    /** 背景遮罩色（不含 alpha，alpha 用 [scrimAlpha]，已含下限） */
    val scrimColor: Color,
    val scrimAlpha: Float,
    val glassAlpha: Float,
    /** 白 sheet 面色：浅色文字模式为白、深色为近黑，随用户主题翻面不写死 */
    val sheetTint: Color,
    /** sheet 内圆角卡片色（预览里 #f3f5f9 那档），由 sheet 面向文字色微混派生 */
    val sheetCardTint: Color,
    /** 玻璃面背景模糊半径（真毛玻璃）；0 = 关 */
    val glassBlurRadius: Dp,
    val blurRadius: Dp,
    val hasBackgroundImage: Boolean,
    /** 是否设了动态视频壁纸（与背景图二选一，设视频时图片路径已被清掉） */
    val hasBackgroundVideo: Boolean,
) {
    /**
     * 播放页是否透出视频壁纸：设了视频且用户开关开着。
     * 判定只在这里做一次，播放页流体层只读它，不许各页自己猜——
     * 此前流体层只认 hasBackgroundImage，设视频清图片后恒走不透明底，
     * 视频层被整页盖死，这正是「播放页看不到动态壁纸」的根因。
     */
    val playerShowsVideoWallpaper: Boolean
        get() = hasBackgroundVideo && settings.playerVideoWallpaperEnabled
    /** 实际生效的文字深浅（随背景图模式已按采样亮度判定），页面只读它 */
    val darkText: Boolean get() = settings.effectiveDarkText
}

/**
 * 全 App 圆角令牌（唯一出处）：设置条目/卡片走 medium 大圆角，
 * 底部 sheet 只圆顶部两角。改圆角只改这里，不逐页写死数值。
 */
object YieYuShapes {
    // 令牌保留 RoundedCornerShape 本型（CornerBasedShape 子型）：
    // Material Shapes 只收 CornerBasedShape，声明成宽泛 Shape 会在收口处丢类型；
    // 普通 Shape 参数处协变可用，无需任何调用方转换。
    val small: RoundedCornerShape = RoundedCornerShape(16.dp)
    val medium: RoundedCornerShape = RoundedCornerShape(24.dp)
    val large: RoundedCornerShape = RoundedCornerShape(28.dp)
    val extraLarge: RoundedCornerShape = RoundedCornerShape(36.dp)
    /** 底部 sheet：顶部大圆角，底部贴屏不圆 */
    val sheet: RoundedCornerShape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp)
    val pill: RoundedCornerShape = RoundedCornerShape(50)
    /** 设置卡片分组 */
    val card: RoundedCornerShape = medium
    /** 对话框（Material extraLarge 同口径） */
    val dialog: RoundedCornerShape = extraLarge
}

/** 强调色色板：只是取色快捷方式，不是预设主题——选完仍可继续调其余每一项 */
val AccentSwatches: List<Int> = listOf(
    0xFF3D5A80.toInt(), // 墨蓝
    0xFFC0492F.toInt(), // 朱砂
    0xFF2E7D6B.toInt(), // 青瓷
    0xFF7C4DFF.toInt(), // 紫
    0xFFD81B60.toInt(), // 玫红
    0xFFF2994A.toInt(), // 橙
    0xFF4CAF50.toInt(), // 绿
    0xFF00ACC1.toInt(), // 青
    0xFF8D6E63.toInt(), // 棕
    0xFF546E7A.toInt(), // 灰蓝
)

fun ThemeSettings.toTokens(): YieYuTokens {
    val s = normalized()
    val darkText = s.effectiveDarkText
    // 强调色也当文字用（分组标题/链接/当前歌词行），按正文门槛 4.5:1 修正，
    // 不能只够大字门槛——截图里蓝紫分组标题在浅图上就是这么糊的
    val accentArgb = Contrast.ensureContrast(s.accentArgb, darkText, Contrast.AA_NORMAL_TEXT)
    val accent = Color(accentArgb)
    val onBackground = if (darkText) Color(0xFF16232F) else Color(0xFFF7FAFD)
    // 副文字不用 alpha 稀释（叠在未知背景上对比度不可控），
    // 用实色并同样修正到 4.5:1，层级靠明度差不靠透明
    val onBackgroundVariant = Color(
        Contrast.ensureContrast(
            Contrast.mix(
                if (darkText) 0xFF16232F.toInt() else 0xFFF7FAFD.toInt(),
                if (darkText) 0xFFFFFFFF.toInt() else 0xFF000000.toInt(),
                0.28f,
            ),
            darkText,
            Contrast.AA_NORMAL_TEXT,
        ),
    )
    val backgroundBase = if (darkText) {
        Color(Contrast.mix(0xFFF4F8FC.toInt(), s.accentArgb, 0.08f))
    } else {
        Color(Contrast.mix(0xFF0B0E14.toInt(), s.accentArgb, 0.14f))
    }
    val sheetTint = when (darkText) {
        true -> Color.White
        false -> Color(Contrast.mix(0xFF141922.toInt(), s.accentArgb, 0.08f))
    }
    return YieYuTokens(
        settings = s,
        accent = accent,
        onAccent = Color(Contrast.bestOnColor(accentArgb)),
        backgroundBase = backgroundBase,
        onBackground = onBackground,
        onBackgroundVariant = onBackgroundVariant,
        // 玻璃与文字反相：浅色文字压深色玻璃，深色文字压白色玻璃，
        // 这样任意背景图上卡片里的字都有稳定的底
        glassTint = if (darkText) Color.White else Color(0xFF10131A),
        glassBorder = onBackground.copy(alpha = 0.28f),
        onGlass = onBackground,
        onGlassVariant = onBackgroundVariant,
        scrimColor = if (darkText) Color.White else Color.Black,
        // 遮罩厚度取用户滑杆与「盖住图里最不利分区所需」的大者：
        // 浅图里的深色亭子/山体、深图里的亮区，都靠这层兜底
        scrimAlpha = maxOf(s.scrimAlpha, s.requiredScrimAlpha()),
        glassAlpha = s.glassAlpha,
        sheetTint = sheetTint,
        sheetCardTint = Color(
            Contrast.mix(sheetTint.toArgb(), onBackground.toArgb(), 0.06f),
        ),
        glassBlurRadius = s.glassBlurRadiusDp.dp,
        blurRadius = s.blurRadiusDp.dp,
        hasBackgroundImage = s.backgroundImagePath != null,
        hasBackgroundVideo = s.backgroundVideoPath != null,
    )
}

val LocalYieYuTokens = staticCompositionLocalOf { ThemeSettings().toTokens() }
