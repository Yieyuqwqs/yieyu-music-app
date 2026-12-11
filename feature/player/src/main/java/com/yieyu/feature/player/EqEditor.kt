package com.yieyu.feature.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import kotlin.math.log10

/** dB 取值范围：±12dB，跟老项目一致（超过这个范围 31 段窄带很容易啸叫） */
private const val EQ_MIN_DB = -12f
private const val EQ_MAX_DB = 12f

/**
 * 31 段均衡编辑器。
 *
 * 两件东西一起给：
 * 1. 上面的曲线图 —— 一眼看出整体形状（横轴对数频率，纵轴 dB）
 * 2. 下面 31 根推子 —— 逐段精调，横向滚动
 *
 * 曲线由 [gains] 实时重算，拖动推子时图形跟着动，不用等确认。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EqEditor(
    gains: FloatArray,
    enabled: Boolean,
    preset: EqPreset,
    customName: String? = null,
    onGain: (index: Int, db: Float) -> Unit,
    onEnabled: (Boolean) -> Unit,
    onPreset: (EqPreset) -> Unit,
    onResetGains: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("31 段均衡") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用", style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = enabled, onCheckedChange = onEnabled)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (enabled) "C 层工作中" else "已旁路（逐字节直通）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                EqCurve(
                    gains = gains,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .padding(top = 10.dp),
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EqPreset.entries.filter { it != EqPreset.OFF }.forEach { item ->
                        FilterChip(
                            // 自定义曲线生效时内置预设不高亮，两边互斥
                            selected = preset == item && customName == null,
                            onClick = { onPreset(item) },
                            label = { Text(item.label) },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = onResetGains,
                        label = { Text("归零") },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    gains.forEachIndexed { index, db ->
                        BandColumn(
                            hz = EQ_BAND_HZ.getOrElse(index) { 0 },
                            db = db,
                            onChange = { onGain(index, it) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("完成") }
        },
    )
}

/** 曲线：横轴对数频率，纵轴 dB；0dB 画一条淡线做基准 */
@Composable
private fun EqCurve(gains: FloatArray, modifier: Modifier = Modifier) {
    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    val zeroColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)

    Canvas(modifier = modifier) {
        if (gains.isEmpty()) return@Canvas
        val mid = size.height / 2f
        drawLine(
            color = zeroColor,
            start = Offset(0f, mid),
            end = Offset(size.width, mid),
            strokeWidth = 1f,
        )

        val first = log10(EQ_BAND_HZ.first().toFloat())
        val last = log10(EQ_BAND_HZ.last().toFloat())
        val span = (last - first).takeIf { it > 0f } ?: 1f

        val points = gains.mapIndexed { index, db ->
            val hz = EQ_BAND_HZ.getOrElse(index) { 20 }
            val x = (log10(hz.toFloat()) - first) / span * size.width
            val y = mid - (db.coerceIn(EQ_MIN_DB, EQ_MAX_DB) / EQ_MAX_DB) * mid
            Offset(x, y)
        }

        val path = Path().apply {
            moveTo(points.first().x, mid)
            points.forEach { lineTo(it.x, it.y) }
            lineTo(points.last().x, mid)
            close()
        }
        drawPath(path, color = fillColor)

        val stroke = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        drawPath(stroke, color = lineColor, style = Stroke(width = 2.5f, cap = StrokeCap.Round))

        points.forEach { point ->
            drawCircle(color = lineColor, radius = 2.5f, center = point)
        }
    }
}

/** 单段推子：竖直排列的窄条 + 频率标签 */
@Composable
private fun BandColumn(hz: Int, db: Float, onChange: (Float) -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier.size(width = 40.dp, height = 132.dp),
            contentAlignment = Alignment.Center,
        ) {
            Slider(
                value = db,
                onValueChange = onChange,
                valueRange = EQ_MIN_DB..EQ_MAX_DB,
                modifier = Modifier.width(132.dp).rotate(-90f),
            )
        }
        Text(
            text = formatBandHz(hz),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Light,
            color = if (db == 0f) {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.primary
            },
        )
        Text(
            text = if (db > 0.05f) {
                "+${kotlin.math.round(db).toInt()}"
            } else if (db < -0.05f) {
                "${kotlin.math.round(db).toInt()}"
            } else {
                "0"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 20 → "20"，1000 → "1k"，16000 → "16k" */
internal fun formatBandHz(hz: Int): String = when {
    hz >= 1000 -> (hz / 1000f).toString().removeSuffix(".0") + "k"
    else -> hz.toString()
}
