package com.yieyu.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.lyricContentPaddingPx
import com.yieyu.core.ui.rememberLyricCenterState
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 歌词居中回归：contentPadding ≠ 0 时当前行视觉中心必须落在
 * 视口正中心。历史根因是把 visibleItemsInfo.offset（以 padding
 * 起点为原点）当视口坐标，当前行系统性沉底一个 padding 量，
 * 而旧单测全在 padding=0 的假坐标里自洽、一直绿。这里断言
 * 语义树里的真实视觉 bounds，不用 offset 坐标自证。
 */
class LyricCenterComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun currentLineLandsAtVisualCenterWithHalfViewportPadding() {
        val lines = List(60) { "line-$it" }
        val target = 30
        compose.setContent {
            val density = LocalDensity.current
            val viewportPx = with(density) { 400.dp.toPx() }
            val desiredPx = viewportPx / 2f
            val paddingPx = lyricContentPaddingPx(viewportPx, desiredPx)
            val center = rememberLyricCenterState(
                linesKey = "test",
                targetIndex = target,
                viewportPx = viewportPx,
                desiredCenterPx = desiredPx,
                contentPaddingPx = paddingPx,
                estimatedItemPx = with(density) { 40.dp.toPx() },
                animationEnabled = false,
            )
            Box(Modifier.height(400.dp).testTag("lyricRoot")) {
                LazyColumn(
                    state = center.listState,
                    contentPadding = PaddingValues(
                        vertical = with(density) { paddingPx.toDp() },
                    ),
                ) {
                    itemsIndexed(lines) { index, line ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .testTag("line-$index"),
                        ) { Text(line) }
                    }
                }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            val root = compose.onNodeWithTag("lyricRoot")
                .fetchSemanticsNode().boundsInRoot
            val line = compose.onNodeWithTag("line-$target")
                .fetchSemanticsNode().boundsInRoot
            abs(line.center.y - root.center.y) <= 4f
        }
        val root = compose.onNodeWithTag("lyricRoot")
            .fetchSemanticsNode().boundsInRoot
        val line = compose.onNodeWithTag("line-$target")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "当前行视觉中心 ${line.center.y} 应在视口中心 ${root.center.y}",
            abs(line.center.y - root.center.y) <= 4f,
        )
    }
}
