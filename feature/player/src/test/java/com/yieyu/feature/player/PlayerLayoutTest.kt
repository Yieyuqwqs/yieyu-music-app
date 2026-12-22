package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.618 软锚点播放页布局：锚点是区间不是铁律，人体工程学触控尺寸是硬下限，矮屏只缩黑胶不缩操作区。 */
class PlayerLayoutTest {

    @Test
    fun tallPhone_hitsSoftAnchors() {
        // 常见高屏内容区（已扣系统栏）：390x850
        val m = playerLayoutMetrics(390f, 850f)
        // 黑胶约屏宽 85%，中心约屏高 34%
        assertEquals(0.85f, m.coverDiameterDp / 390f, 0.02f)
        assertEquals(0.34f, m.coverCenterYDp / 850f, 0.02f)
        // 歌名约 57% 进入操作区（0.618 软锚点微调）
        assertEquals(0.57f, m.titleTopYDp / 850f, 0.03f)
    }

    @Test
    fun typicalPhone_staysNearAnchors() {
        val m = playerLayoutMetrics(360f, 760f)
        assertTrue(m.coverDiameterDp / 360f in 0.80f..0.88f)
        assertTrue(m.coverCenterYDp / 760f in 0.29f..0.37f)
        assertTrue(m.titleTopYDp / 760f in 0.51f..0.60f)
    }

    @Test
    fun shortScreen_shrinksCoverNotControls() {
        val tall = playerLayoutMetrics(360f, 850f)
        val short = playerLayoutMetrics(360f, 640f)
        assertTrue(short.coverDiameterDp < tall.coverDiameterDp)
        assertTrue(short.statusSlotHeightDp <= tall.statusSlotHeightDp)
        // 操作区规格恒定：进度热区/主行/次行不被比例压缩
        assertEquals(62f, PlayerLayoutSpec.PROGRESS_DP, 0.001f)
        assertEquals(72f, PlayerLayoutSpec.MAIN_ROW_DP, 0.001f)
        assertEquals(48f, PlayerLayoutSpec.SECONDARY_ROW_DP, 0.001f)
        // 矮屏总高仍闭合：各段之和不超内容高
        val total = PlayerLayoutSpec.TOP_BAR_DP + short.coverTopGapDp +
            short.coverDiameterDp + short.coverTitleGapDp +
            PlayerLayoutSpec.TITLE_BLOCK_DP + short.lyricWindowHeightDp +
            short.spectrumHeightDp + short.statusSlotHeightDp +
            PlayerLayoutSpec.BOTTOM_CONTROLS_DP
        assertEquals(640f, total, 0.5f)
    }

    @Test
    fun tablet_surplusGrowsLyricWindowNotCover() {
        val m = playerLayoutMetrics(800f, 1000f)
        // 黑胶封顶屏高 40%，富余长歌词窗，锚点仍在区间内
        assertEquals(400f, m.coverDiameterDp, 0.5f)
        assertTrue(m.lyricWindowHeightDp > 84f)
        assertTrue(m.coverCenterYDp / 1000f in 0.30f..0.40f)
        assertTrue(m.titleTopYDp / 1000f in 0.52f..0.62f)
    }

    @Test
    fun unmeasured_fallsBackToSaneLayout() {
        val m = playerLayoutMetrics(0f, 0f)
        assertTrue(m.coverDiameterDp >= 96f)
        assertTrue(m.lyricWindowHeightDp >= 60f)
        assertTrue(m.lyricsControlsBottomGapDp in 36f..52f)
    }

    @Test
    fun lyricWindow_tallEnoughForCurrentAndNeighbourLines() {
        // 歌词窗太矮只剩一两行还被景深压暗 = 看不到歌词；常见屏至少 84dp，矮屏至少 72dp
        assertTrue(playerLayoutMetrics(390f, 850f).lyricWindowHeightDp >= 84f)
        assertTrue(playerLayoutMetrics(360f, 760f).lyricWindowHeightDp >= 84f)
        assertTrue(playerLayoutMetrics(360f, 640f).lyricWindowHeightDp >= 72f)
    }

    @Test
    fun lyricsControls_liftedIntoThumbZone() {
        // 歌词页操作区抬离底边，与封面页同高不跳位
        assertEquals(52f, playerLayoutMetrics(390f, 850f).lyricsControlsBottomGapDp, 0.5f)
        assertTrue(playerLayoutMetrics(360f, 640f).lyricsControlsBottomGapDp >= 36f)
    }
}
