package com.yieyu.core.player

/** 动态壁纸掉帧降级阶梯：持续掉帧先降分辨率/帧率，再停动态显首帧；
 * 恢复需长稳定期迟滞防抖。只动壁纸解码，绝不碰音频链。 */
enum class WallpaperTier(val maxWidth: Int, val maxHeight: Int, val maxFps: Int) {
    FULL(1280, 720, 30),
    REDUCED(960, 540, 24),
    STATIC(0, 0, 0),
    ;

    fun steppedDown(): WallpaperTier =
        entries[(ordinal + 1).coerceAtMost(entries.lastIndex)]

    fun steppedUp(): WallpaperTier =
        entries[(ordinal - 1).coerceAtLeast(0)]
}

/** 帧时间判定状态机（纯函数，单测守迟滞口径）。 */
data class WallpaperDegradeState(
    val tier: WallpaperTier = WallpaperTier.FULL,
    val jankStreak: Int = 0,
    val goodStreak: Int = 0,
) {
    /** 喂一帧帧间隔：>34ms 算掉帧；连续 90 帧掉帧降一档，
     * 连续 600 帧流畅升一档（单帧尖峰不触发）。 */
    fun onFrame(frameMs: Long): WallpaperDegradeState = when {
        frameMs > JANK_FRAME_MS -> when {
            jankStreak + 1 >= JANK_STREAK_TO_DEGRADE -> copy(
                tier = tier.steppedDown(), jankStreak = 0, goodStreak = 0,
            )
            else -> copy(jankStreak = jankStreak + 1, goodStreak = 0)
        }
        else -> when {
            tier != WallpaperTier.FULL &&
                goodStreak + 1 >= GOOD_STREAK_TO_RECOVER -> copy(
                tier = tier.steppedUp(), jankStreak = 0, goodStreak = 0,
            )
            else -> copy(jankStreak = 0, goodStreak = goodStreak + 1)
        }
    }

    companion object {
        const val JANK_FRAME_MS = 34L
        const val JANK_STREAK_TO_DEGRADE = 90
        const val GOOD_STREAK_TO_RECOVER = 600
    }
}

/** 帧监测 holder：streak 只活在普通变量里，不进 Compose 状态逐帧重组。 */
class WallpaperDegradeHolder {
    private var state = WallpaperDegradeState()

    fun onFrame(frameMs: Long): WallpaperTier {
        state = state.onFrame(frameMs)
        return state.tier
    }
}
