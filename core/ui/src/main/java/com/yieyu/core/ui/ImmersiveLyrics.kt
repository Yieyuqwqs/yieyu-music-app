package com.yieyu.core.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class LyricLineUi(val timeMs: Long, val text: String, val translation: String? = null)

/** 全屏沉浸歌词：当前行呼吸高亮，自动滚动居中 */
@Composable
fun ImmersiveLyrics(
    lines: List<LyricLineUi>,
    positionMs: Long,
    modifier: Modifier = Modifier,
    highlight: Color = Color.White,
) {
    if (lines.isEmpty()) {
        Box(modifier.fillMaxSize(), Alignment.Center) {
            Text("暂无歌词", color = Color.White.copy(alpha = 0.6f))
        }
        return
    }

    val activeIndex = lines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
    val listState = rememberLazyListState()

    LaunchedEffect(activeIndex) {
        listState.animateScrollToItem((activeIndex - 3).coerceAtLeast(0))
    }

    val transition = rememberInfiniteTransition(label = "breath")
    val breath by transition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
        label = "breath-alpha",
    )

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 180.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        itemsIndexed(lines) { index, line ->
            val isActive = index == activeIndex
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp)
                    .alpha(if (isActive) breath else 1f),
            ) {
                Text(
                    text = line.text,
                    fontSize = if (isActive) 22.sp else 16.sp,
                    lineHeight = 30.sp,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isActive) highlight else Color.White.copy(alpha = 0.45f),
                    textAlign = TextAlign.Center,
                )
                // 译文（C 解析器解析 + 领域层按时间对齐合并）
                line.translation?.let { text ->
                    Text(
                        text = text,
                        fontSize = if (isActive) 15.sp else 13.sp,
                        lineHeight = 20.sp,
                        color = if (isActive) {
                            highlight.copy(alpha = 0.78f)
                        } else {
                            Color.White.copy(alpha = 0.32f)
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
    }
}
