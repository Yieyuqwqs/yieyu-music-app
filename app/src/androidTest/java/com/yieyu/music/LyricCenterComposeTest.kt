package com.yieyu.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.LyricAnchorBasis
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.lyricEffects
import com.yieyu.core.ui.LyricAnchorColumn
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 歌词锚点回归（坤音每行 Animatable 法）：当前行视觉中心必须
 * 落在锚点（视口正中心），换行后新当前行同样落锚点。
 * 历史根因是滚 LazyColumn 时 offset 坐标系错位系统性沉底；
 * 这里断言语义树真实视觉 bounds，不用内部坐标自证。
 */
class LyricCenterComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun activeLineLandsOnAnchorAndFollowsLineChange() {
        val lines = List(60) { "line-$it" }
        var active by mutableIntStateOf(30)
        compose.setContent {
            val density = LocalDensity.current
            val viewportPx = with(density) { 400.dp.toPx() }
            Box(Modifier.height(400.dp).testTag("lyricRoot")) {
                LyricAnchorColumn(
                    linesKey = "test",
                    lineCount = lines.size,
                    activeIndex = active,
                    anchorPx = viewportPx / 2f,
                    viewportPx = viewportPx,
                    estimatedLinePx = with(density) { 40.dp.toPx() },
                    preludeHeightPx = with(density) { 22.dp.toPx() },
                    itemSpacingPx = 0f,
                    effects = ThemeSettings().lyricEffects()
                        .copy(animationEnabled = false, scrollDurationMs = 0),
                    preludeContent = {
                        Box(Modifier.fillMaxWidth().height(22.dp))
                    },
                ) { index, _, _, originalCenterModifier ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .then(originalCenterModifier)
                            .testTag("line-$index"),
                    ) { Text(lines[index]) }
                }
            }
        }
        assertCentered(30)
        // 换行：新当前行锚定正中心，旧行让开一整行高
        compose.runOnIdle { active = 31 }
        assertCentered(31)
        // 首/末行同样可锚定（不靠半屏内边距）
        compose.runOnIdle { active = 0 }
        assertCentered(0)
        compose.runOnIdle { active = 59 }
        assertCentered(59)
    }

    @Test
    fun originalCenterLandsOnAnchorBlockCenterBelow() {
        // 整块 80dp（原文 40 + 译文 40）：默认原文中心口径下
        // 原文中心落锚点、整块中心在锚点下方 20dp；切整块口径
        // 后整块中心落锚点。断言语义树真实 bounds，不自证。
        var basis by androidx.compose.runtime.mutableStateOf(
            LyricAnchorBasis.ORIGINAL_CENTER,
        )
        compose.setContent {
            val density = LocalDensity.current
            val viewportPx = with(density) { 400.dp.toPx() }
            Box(Modifier.height(400.dp).testTag("lyricRoot")) {
                LyricAnchorColumn(
                    linesKey = "original-center",
                    lineCount = 20,
                    activeIndex = 10,
                    anchorPx = viewportPx / 2f,
                    viewportPx = viewportPx,
                    estimatedLinePx = with(density) { 80.dp.toPx() },
                    preludeHeightPx = with(density) { 22.dp.toPx() },
                    itemSpacingPx = 0f,
                    effects = ThemeSettings(lyricAnchorBasis = basis)
                        .lyricEffects()
                        .copy(animationEnabled = false, scrollDurationMs = 0),
                    preludeContent = {
                        Box(Modifier.fillMaxWidth().height(22.dp))
                    },
                ) { index, _, _, originalCenterModifier ->
                    Column(
                        Modifier.fillMaxWidth().testTag("block-$index"),
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(40.dp)
                                .then(originalCenterModifier)
                                .testTag("original-$index"),
                        ) { Text("original-$index") }
                        Box(
                            Modifier.fillMaxWidth().height(40.dp),
                        ) { Text("translation-$index") }
                    }
                }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            val root = compose.onNodeWithTag("lyricRoot")
                .fetchSemanticsNode().boundsInRoot
            val original = compose.onNodeWithTag("original-10")
                .fetchSemanticsNode().boundsInRoot
            abs(original.center.y - root.center.y) <= 4f
        }
        val root = compose.onNodeWithTag("lyricRoot")
            .fetchSemanticsNode().boundsInRoot
        val block = compose.onNodeWithTag("block-10")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "整块中心 ${block.center.y} 应在锚点 ${root.center.y} 下方约 20dp",
            block.center.y > root.center.y + 10f,
        )
        // 切整块中心口径：整块中心落锚点
        compose.runOnIdle { basis = LyricAnchorBasis.BLOCK_CENTER }
        compose.waitUntil(timeoutMillis = 5_000) {
            val r = compose.onNodeWithTag("lyricRoot")
                .fetchSemanticsNode().boundsInRoot
            val b = compose.onNodeWithTag("block-10")
                .fetchSemanticsNode().boundsInRoot
            abs(b.center.y - r.center.y) <= 4f
        }
    }

    private fun assertCentered(index: Int) {
        compose.waitUntil(timeoutMillis = 5_000) {
            val root = compose.onNodeWithTag("lyricRoot")
                .fetchSemanticsNode().boundsInRoot
            val line = compose.onNodeWithTag("line-$index")
                .fetchSemanticsNode().boundsInRoot
            abs(line.center.y - root.center.y) <= 4f
        }
        val root = compose.onNodeWithTag("lyricRoot")
            .fetchSemanticsNode().boundsInRoot
        val line = compose.onNodeWithTag("line-$index")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "当前行 $index 视觉中心 ${line.center.y} 应在视口中心 ${root.center.y}",
            abs(line.center.y - root.center.y) <= 4f,
        )
    }
}
