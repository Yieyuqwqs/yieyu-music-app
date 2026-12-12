package com.yieyu.core.ui

import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词跟随/居中纯数学：钉住旧实现的三个偏差——
 * 歌词窗按上一行顶对齐、沉浸歌词按视口中心而非屏幕中心、
 * 内边距不足让首/末行到不了中心。
 */
class LyricFollowTest {

    @Test
    fun centerDelta_zeroWhenItemCenterOnTarget() {
        // 行顶 300、高 64，中心 332；目标中心 332 时偏差为 0
        assertEquals(0f, lyricCenterDeltaPx(300, 64, 332f), 0.001f)
        // 当前行偏下 40px 需要向上滚 40px
        assertEquals(40f, lyricCenterDeltaPx(340, 64, 332f), 0.001f)
        assertEquals(-40f, lyricCenterDeltaPx(260, 64, 332f), 0.001f)
    }

    @Test
    fun screenCenterInList_subtractsTopBarOffset() {
        // 屏幕（根布局）800dp，顶栏把列表推到 110dp 处、视口 690dp：
        // 屏幕中心 400 在列表坐标里是 290，不是视口中心 345——
        // 旧实现按 345 居中，当前行恒在屏幕中心下方 55dp
        assertEquals(
            290f,
            lyricScreenCenterInListPx(rootHeightPx = 800, listTopInRootPx = 110f, viewportPx = 690f),
            0.001f,
        )
        // 量不到根高时退回视口中心；目标钳在视口内
        assertEquals(345f, lyricScreenCenterInListPx(0, 110f, 690f), 0.001f)
        assertEquals(0f, lyricScreenCenterInListPx(800, 500f, 690f), 0.001f)
        assertEquals(690f, lyricScreenCenterInListPx(800, -400f, 690f), 0.001f)
    }

    @Test
    fun desiredCenter_screenBasisZeroOffsetIsScreenCenter() {
        // 基于屏幕 + 应用窗口参照 + 偏移 0：落点就是屏幕正中心
        // 换算到列表坐标（根高 2400、列表顶 180、视口 2220 → 1020），
        // 不是视口底、也不是视口中心 1110
        assertEquals(
            1020f,
            lyricDesiredCenterPx(
                basis = LyricCenterBasis.SCREEN,
                reference = LyricCenterReference.APP_WINDOW,
                offsetPercent = 0f,
                viewportPx = 2220f,
                rootHeightPx = 2400,
                listTopInRootPx = 180f,
            ),
            0.001f,
        )
        // 偏移按基准高平移：基于屏幕 +10% = 下移根高一成
        assertEquals(
            1260f,
            lyricDesiredCenterPx(
                basis = LyricCenterBasis.SCREEN,
                reference = LyricCenterReference.APP_WINDOW,
                offsetPercent = 10f,
                viewportPx = 2220f,
                rootHeightPx = 2400,
                listTopInRootPx = 180f,
            ),
            0.001f,
        )
        // 基于歌词区域 + 歌词区域参照 + 偏移 0：视口自身中心
        assertEquals(
            1110f,
            lyricDesiredCenterPx(
                basis = LyricCenterBasis.LYRIC_AREA,
                reference = LyricCenterReference.LYRIC_AREA,
                offsetPercent = 0f,
                viewportPx = 2220f,
                rootHeightPx = 2400,
                listTopInRootPx = 180f,
            ),
            0.001f,
        )
        // 量不到根高（首帧未测量）退回视口中心，不贴底不贴顶
        assertEquals(
            1110f,
            lyricDesiredCenterPx(
                basis = LyricCenterBasis.SCREEN,
                reference = LyricCenterReference.APP_WINDOW,
                offsetPercent = 0f,
                viewportPx = 2220f,
                rootHeightPx = 0,
                listTopInRootPx = 0f,
            ),
            0.001f,
        )
    }

    @Test
    fun contentPadding_coversBothEnds() {
        // 视口 690、目标中心 290：内边距须盖住 max(290, 400)=400，
        // 否则末行被滚动范围钳住到不了中心（旧 180dp 两端都不够）
        assertEquals(400f, lyricContentPaddingPx(690f, 290f), 0.001f)
        // 歌词窗 78dp、中心 39：内边距 39，首行中心能落到 39
        // （旧 52dp 时首行中心最低 52+行高/2，永远在中心下方）
        assertEquals(39f, lyricContentPaddingPx(78f, 39f), 0.001f)
    }

    @Test
    fun lazyIndex_preludeItemShiftsLines() {
        assertEquals(0, lyricLazyIndex(activeIndex = -1, hasPreludeItem = true))
        assertEquals(0, lyricLazyIndex(activeIndex = 0, hasPreludeItem = false))
        assertEquals(6, lyricLazyIndex(activeIndex = 5, hasPreludeItem = true))
        assertEquals(5, lyricLazyIndex(activeIndex = 5, hasPreludeItem = false))
    }

    @Test
    fun correctionStep_walksRemainingDeltaByRemainingProgress() {
        // 进度过半：走掉剩余偏差的一半
        assertEquals(50f, lyricCorrectionStepPx(100f, 0f, 0.5f), 0.001f)
        // 已走一半、再推进到 3/4：剩余进度 0.5 里新推进 0.25，
        // 走剩余偏差的一半——行高变化改的只是重测的偏差，落点不变
        assertEquals(25f, lyricCorrectionStepPx(50f, 0.5f, 0.75f), 0.001f)
        // 进度到 1：全部剩余偏差一次走完，精确落稳不留残差
        assertEquals(-12f, lyricCorrectionStepPx(-12f, 0.9f, 1f), 0.001f)
        assertEquals(7f, lyricCorrectionStepPx(7f, 1f, 1f), 0.001f)
        // 进度没推进就不滚（帧重复/暂停时不空转位移）
        assertEquals(0f, lyricCorrectionStepPx(80f, 0.4f, 0.4f), 0.001f)
    }

    @Test
    fun correctionDuration_scalesWithResidual() {
        // 残差一整行：用满跟随时长
        assertEquals(600, lyricCorrectionDurationMs(180f, 180f, 600))
        // 残差超过一行也封顶，不比正常跟随还慢
        assertEquals(600, lyricCorrectionDurationMs(400f, 180f, 600))
        // 小残差快速落稳：旧实现 3px 也滚满 600ms 慢漂移回跳
        assertEquals(120, lyricCorrectionDurationMs(3f, 180f, 600))
        // 半行残差用一半时长；负残差（偏上）同口径
        assertEquals(300, lyricCorrectionDurationMs(-90f, 180f, 600))
        // 跟随时长本身很短/为零时不放大
        assertEquals(80, lyricCorrectionDurationMs(3f, 180f, 80))
        assertEquals(0, lyricCorrectionDurationMs(90f, 180f, 0))
    }

    @Test
    fun naturalAdvance_onlyAdjacentForwardIsSingleDirection() {
        assertTrue(lyricNaturalAdvance(3, 4))
        // seek 跳行/回退/同一行都不是自然推进，允许双向定位
        assertFalse(lyricNaturalAdvance(3, 8))
        assertFalse(lyricNaturalAdvance(3, 2))
        assertFalse(lyricNaturalAdvance(3, 3))
        assertFalse(lyricNaturalAdvance(Int.MIN_VALUE, 0))
    }

    @Test
    fun forwardOnly_seekRerunAfterCancelStaysBidirectional() {
        // seek 6→3：双向定位；居中被取消后 previous 仍是 6，
        // 重跑同一行仍双向（旧实现提前提交 previous=3，
        // 重跑误判同行几何变化、反向校正被钳死）
        assertFalse(lyricForwardOnly(true, false, 6, 3))
        assertFalse(lyricForwardOnly(true, false, 6, 3))
        // 只有自然推进单向；同行几何/设置变化双向重居中
        // （改居中设置后当前行必须能回到新目标，旧口径钳死反向
        // 校正，设置看起来完全无效）；首跟随/浏览恢复双向
        assertTrue(lyricForwardOnly(true, false, 3, 4))
        assertFalse(lyricForwardOnly(true, false, 3, 3))
        assertFalse(lyricForwardOnly(false, false, 3, 4))
        assertFalse(lyricForwardOnly(true, true, 3, 4))
    }

    @Test
    fun estimatedItemPx_usesVisibleMedianNotFixedGuess() {
        // 可见行真实高度中位数（含间奏槽位），前奏小项不拉偏
        assertEquals(180f, lyricEstimatedItemPx(listOf(44, 180, 190, 175), 72f), 0.001f)
        // 量不到可见行才用固定估算
        assertEquals(72f, lyricEstimatedItemPx(emptyList(), 72f), 0.001f)
        assertEquals(72f, lyricEstimatedItemPx(listOf(0), 72f), 0.001f)
    }

    @Test
    fun coarseScrollOffset_centersEstimatedItem() {
        // 目标中心 300、行高估算 180、顶部内边距 400：
        // 行顶应落 300-90=210，即从内边距位置再上滚 190
        assertEquals(190, lyricCoarseScrollOffsetPx(300f, 180f, 400f))
    }

    @Test
    fun staggerStartOffset_neverSnapsBackToFullAmplitude() {
        // 上一轮错落已爬回 4px 就换行：补到满幅 28，不回跳
        assertEquals(28f, lyricStaggerStartOffset(4f, 28f, 1), 0.001f)
        // 当前位移已超满幅（强度调小）：保持当前值连续爬回
        assertEquals(40f, lyricStaggerStartOffset(40f, 28f, 1), 0.001f)
        // 回退方向对称；无方向归零
        assertEquals(-28f, lyricStaggerStartOffset(-4f, 28f, -1), 0.001f)
        assertEquals(-40f, lyricStaggerStartOffset(-40f, 28f, -1), 0.001f)
        assertEquals(0f, lyricStaggerStartOffset(10f, 28f, 0), 0.001f)
    }

    @Test
    fun springStep_monotonicToCenterNoOvershoot() {
        // 临界阻尼：误差单调收敛、永不越过中心弹回来；
        // 偏上（负误差）也平滑回中心，不钳死攒残差整段跳
        var delta = 180f
        var velocity = 0f
        repeat(120) {
            val (step, nextVelocity) = lyricSpringStepPx(delta, velocity, 1f / 60f, lyricSpringOmega(600))
            assertTrue(step >= -0.001f)
            delta -= step
            velocity = nextVelocity
            assertTrue(delta >= -0.001f)
        }
        assertEquals(0f, delta, 1f)
        var upDelta = -60f
        var upVelocity = 400f
        repeat(120) {
            val (step, nextVelocity) = lyricSpringStepPx(upDelta, upVelocity, 1f / 60f, lyricSpringOmega(600))
            upDelta -= step
            upVelocity = nextVelocity
            assertTrue(upDelta <= 0.001f)
        }
        assertEquals(0f, upDelta, 1f)
    }

    @Test
    fun springStep_velocityCarriesAcrossLines() {
        // 上一句滚动速度保留：新一句起步不从零加速（僵硬一跳一停的根源）
        val (stepFromRest, _) = lyricSpringStepPx(180f, 0f, 1f / 60f, lyricSpringOmega(600))
        val (stepCarried, _) = lyricSpringStepPx(180f, 500f, 1f / 60f, lyricSpringOmega(600))
        assertTrue(stepCarried > stepFromRest)
        // 时长设置越短弹簧越硬
        assertTrue(lyricSpringOmega(300) > lyricSpringOmega(900))
    }

    @Test
    fun estimatedDelta_extrapolatesFromAnchor() {
        // 锚行中心 300、目标在下两行、行高 180：偏差 300+360-320=340
        assertEquals(
            340f,
            lyricEstimatedDeltaPx(7, 5, 210, 180, 180f, 320f),
            0.001f,
        )
    }

    @Test
    fun followScroll_forwardOnlyNeverScrollsBack() {
        // 自然推进：只许内容上移，反向校正钳成 0，不回跳
        assertEquals(40f, lyricFollowScrollPx(40f, forwardOnly = true), 0.001f)
        assertEquals(0f, lyricFollowScrollPx(-40f, forwardOnly = true), 0.001f)
        // seek/手动恢复：双向原样
        assertEquals(-40f, lyricFollowScrollPx(-40f, forwardOnly = false), 0.001f)
    }
}
