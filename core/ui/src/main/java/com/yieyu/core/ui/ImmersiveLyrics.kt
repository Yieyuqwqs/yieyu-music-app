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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 一个字块的时间轴（逐字歌词）；为空表示这行只有行级时间 */
data class LyricWordUi(val text: String, val startMs: Long, val durationMs: Long = 0L)

data class LyricLineUi(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
    /** 音译（罗马音）；null = 这首没有 */
    val roma: String? = null,
    val words: List<LyricWordUi> = emptyList(),
)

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
                if (isActive && line.words.isNotEmpty()) {
                    // 逐字：当前行按"唱到第几个字"上色，跟的是播放位置而不是动画时钟
                    Text(
                        text = wordedText(line.words, positionMs, highlight),
                        fontSize = 22.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                } else {
                    Text(
                        text = line.text,
                        fontSize = if (isActive) 22.sp else 16.sp,
                        lineHeight = 30.sp,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isActive) highlight else Color.White.copy(alpha = 0.45f),
                        textAlign = TextAlign.Center,
                    )
                }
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
                // 音译（同上合并逻辑；日韩曲才有，中文曲不占位）
                line.roma?.let { text ->
                    Text(
                        text = text,
                        fontSize = if (isActive) 13.sp else 11.sp,
                        lineHeight = 16.sp,
                        color = if (isActive) {
                            highlight.copy(alpha = 0.62f)
                        } else {
                            Color.White.copy(alpha = 0.24f)
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
        }
    }
}

/**
 * 把一行歌词按"已唱 / 未唱"上色。
 *
 * 两个细节：
 * 1. `durationMs` 为 0 的字块（部分歌词只给起始时间）用它下一个字的开始时间当结束，
 *    最后一个字用 600ms 兜底——否则那一个字会瞬间跳完，看起来像卡了一下；
 * 2. 上色粒度是真的按字：当前字按已过去的比例点亮前 N 个字符，
 *    所以长句里也能看到"一个字一个字出来"。
 */
private fun wordedText(
    words: List<LyricWordUi>,
    positionMs: Long,
    active: Color,
): AnnotatedString {
    val dim = Color.White.copy(alpha = 0.45f)
    return buildAnnotatedString {
        words.forEachIndexed { index, word ->
            val start = word.startMs
            val end = when {
                word.durationMs > 0L -> word.startMs + word.durationMs
                else -> words.getOrNull(index + 1)?.startMs ?: (word.startMs + 600L)
            }
            val progress = when {
                positionMs <= start -> 0f
                end <= start -> 1f
                else -> ((positionMs - start).toFloat() / (end - start)).coerceIn(0f, 1f)
            }
            val lit = (word.text.length * progress).toInt().coerceIn(0, word.text.length)
            if (lit > 0) {
                withStyle(SpanStyle(color = active)) { append(word.text.substring(0, lit)) }
            }
            if (lit < word.text.length) {
                withStyle(SpanStyle(color = dim)) { append(word.text.substring(lit)) }
            }
        }
    }
}
