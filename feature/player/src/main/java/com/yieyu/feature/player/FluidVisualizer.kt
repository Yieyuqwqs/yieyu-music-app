package com.yieyu.feature.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** 全屏流体可视化：频谱驱动粒子流场，点按任意处退出。 */
@Composable
fun FluidVisualizer(
    spectrumFlow: StateFlow<FloatArray>,
    beatPulseFlow: StateFlow<Float>,
    beatPulseEnabled: Boolean,
    title: String?,
    artist: String?,
    coverColor: Color,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    // 本页只读 StateFlow 快照不收集：显式订阅告诉播放器有人看，
    // 频谱门控才不会把这页冻住；退到后台订阅随生命周期撤掉
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, spectrumFlow, beatPulseFlow) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { spectrumFlow.collect {} }
            launch { beatPulseFlow.collect {} }
        }
    }
    val quality = remember(context) { detectFluidQuality(context) }
    val field = remember(quality) { FluidField(quality.particleCount) }

    // 看可视化时保持亮屏（退出即恢复），不然半首歌就黑屏
    DisposableEffect(context) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // 帧时钟：只驱动本叶子重绘。频谱/脉冲用最新值（StateFlow 快照），
    // 不把 20fps 数据收集扩散到整页。
    var frameTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(field, quality) {
        var lastFrameMs = 0L
        var lastStepNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                val nowMs = frameNanos / 1_000_000L
                FluidQuality.shouldDrawFrame(quality, lastFrameMs, nowMs)
                    .takeUnless { it }?.let { return@withFrameNanos }
                val dtSec = lastStepNanos.takeIf { it == 0L }?.let { 1f / 60f }
                    ?: ((frameNanos - lastStepNanos) / 1_000_000_000f)
                // 暂停且能量已衰减到零：跳过积分与重绘，只等频谱回来
                // （帧回调本身很轻，不画 Canvas 才省电）
                val binsNow = spectrumFlow.value
                (field.energy < 0.01f && binsNow.all { it < 0.01f })
                    .takeIf { it }?.let {
                        lastStepNanos = frameNanos
                        return@withFrameNanos
                    }
                lastFrameMs = nowMs
                lastStepNanos = frameNanos
                field.step(
                    dtSec = dtSec,
                    bins = spectrumFlow.value,
                    pulse = beatPulseEnabled.takeIf { it }
                        ?.let { beatPulseFlow.value } ?: 0f,
                )
                frameTick = frameNanos
            }
        }
    }
    // tick 只在 Canvas 绘制阶段读（见下）：整页不因帧时钟重组，
    // 只有绘制失效。旧实现在组合阶段读 tick，每帧重组整棵子树。

    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable { onExit() },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // 绘制阶段读 tick 建立重绘依赖（field 是可变数组）
            @Suppress("UNUSED_EXPRESSION")
            frameTick
            // 背景：封面色径向光晕随低频呼吸，边缘压黑
            val glowRadius = size.minDimension *
                (0.35f + field.bass * 0.45f + field.energy * 0.2f)
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        coverColor.copy(alpha = 0.38f + field.bass * 0.25f),
                        Color.Black,
                    ),
                    center = center,
                    radius = glowRadius.coerceAtLeast(1f),
                ),
            )
            // 粒子轨迹：prev→now 的短线段，颜色按频段在主/副色间分档，
            // 透明度随该频段能量（静音时只剩微光点阵）
            for (i in 0 until field.particleCount) {
                val bandIndex = (field.bandOf(i) * (FluidField.BIN_COUNT - 1))
                    .toInt().coerceIn(0, FluidField.BIN_COUNT - 1)
                val value = field.smoothedBins[bandIndex]
                val color = when {
                    value > 0.45f -> primary
                    value > 0.12f -> secondary
                    else -> primary
                }
                val alpha = 0.10f + value * 0.85f
                val start = Offset(field.prevX[i] * size.width, field.prevY[i] * size.height)
                val end = Offset(field.x[i] * size.width, field.y[i] * size.height)
                drawLine(
                    color = color.copy(alpha = alpha),
                    start = start,
                    end = end,
                    strokeWidth = (1.2f + value * 3.2f).dp.toPx() / 2f,
                    cap = StrokeCap.Round,
                )
                value.takeIf { it > 0.55f }?.let {
                    drawCircle(
                        color = color.copy(alpha = alpha * 0.7f),
                        radius = (1.5f + value * 3f).dp.toPx() / 2f,
                        center = end,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            title?.takeIf { it.isNotBlank() }?.let { titleText ->
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
            artist?.takeIf { it.isNotBlank() }?.let { artistText ->
                Text(
                    text = artistText,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.65f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
            Text(
                text = listOf(
                    "点按任意处退出",
                    "省电档 · 30fps · 点按任意处退出",
                )[(quality == FluidQuality.POWER_SAVER).compareTo(false)],
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.45f),
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** 省电降级判定：系统省电模式 / 低电量未充电（读粘性电量广播，不注册监听） */
private fun detectFluidQuality(context: Context): FluidQuality {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val powerSave = runCatching { powerManager?.isPowerSaveMode == true }
        .getOrDefault(false)
    val battery = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val percent = scale.takeIf { level >= 0 && it > 0 }
        ?.let { level * 100 / it } ?: -1
    val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
    return FluidQuality.choose(powerSave, percent, charging)
}

private fun Context.findActivity(): Activity? =
    generateSequence<Context>(this) { (it as? ContextWrapper)?.baseContext }
        .firstNotNullOfOrNull { it as? Activity }
