package com.yieyu.feature.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.domain.codec.EqPresetJson
import com.yieyu.core.domain.model.EqCurve
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** dB 取值范围：±12dB，跟老项目一致（超过这个范围 31 段窄带很容易啸叫） */
private const val EQ_MIN_DB = -12f
private const val EQ_MAX_DB = 12f

/** 绘图区四边留白：左给 dB 标尺，下给频率标尺 */
private val EQ_PAD_LEFT = 38.dp
private val EQ_PAD_RIGHT = 10.dp
private val EQ_PAD_TOP = 18.dp
private val EQ_PAD_BOTTOM = 26.dp

/** 0dB 吸附半径：划到中线附近自动吸住，不用瞄 */
private const val EQ_ZERO_SNAP_DB = 0.35f

/** 31 段均衡编辑器（全屏）。旧版是弹窗里 31 根横向滚动的窄推子（132dp 高），太小、不跟手。 */
@Composable
internal fun EqEditor(
    gains: FloatArray,
    enabled: Boolean,
    preset: EqPreset,
    customName: String? = null,
    customPresets: List<EqCurve> = emptyList(),
    /** 整条曲线下发：commit=false 拖动预览（不落盘），true 松手提交 */
    onGainsChanged: (gains: FloatArray, commit: Boolean) -> Unit,
    onEnabled: (Boolean) -> Unit,
    onPreset: (EqPreset) -> Unit,
    onCustomApplied: (String) -> Unit = {},
    onSaveCustom: (String) -> Unit = {},
    onDeleteCustom: (String) -> Unit = {},
    /** 预设文件导入：存下并返回实际条数（同名覆盖） */
    onImportCurves: (List<EqCurve>) -> Int = { 0 },
    onResetGains: () -> Unit,
    onClose: () -> Unit,
) {
    // 本地副本驱动画布：手指事件同帧重绘，不等状态流往返（跟手的关键）
    var localGains by remember { mutableStateOf(gains.copyOf()) }
    var dragging by remember { mutableStateOf(false) }
    var activeBand by remember { mutableStateOf<Int?>(null) }
    var saveDialogOpen by remember { mutableStateOf(false) }
    var deleteCandidate by remember { mutableStateOf<String?>(null) }
    // 预设文件导入/导出结果（如实报：成功条数/跳过原因/失败原因）
    var fileMessage by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        // 导出全部自存曲线；一条都没有时导出当前曲线（不导出空文件装样子）
        val curves = customPresets.ifEmpty {
            listOf(
                EqCurve(
                    name = customName ?: "当前曲线",
                    gainsDb = localGains.toList(),
                ),
            )
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)
                        ?.bufferedWriter()?.use { writer ->
                            writer.write(EqPresetJson.export(curves))
                        } ?: error("打不开所选文件")
                }
            }
            fileMessage = result.fold(
                onSuccess = { "已导出 ${curves.size} 条 EQ 预设（JSON，31 段）" },
                onFailure = { "导出失败：${it.message ?: "未知错误"}" },
            )
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            fileMessage = text?.let { importText ->
                when (val parsed = EqPresetJson.import(importText)) {
                    is EqPresetJson.ImportResult.Failure ->
                        "导入失败：${parsed.reason}"
                    is EqPresetJson.ImportResult.Success -> {
                        val saved = onImportCurves(parsed.curves)
                        buildString {
                            append("已导入 $saved 条 EQ 预设（同名覆盖）")
                            parsed.clampedCount.takeIf { it > 0 }?.let {
                                append(
                                    "\n$it 条增益超出 " +
                                        "±12dB，已夹回",
                                )
                            }
                            parsed.skipped.takeIf { it.isNotEmpty() }
                                ?.let { skipped ->
                                    append("\n跳过 ${skipped.size} 条：")
                                    skipped.take(5).forEach {
                                        append("\n· $it")
                                    }
                                    skipped.size.takeIf { it > 5 }?.let {
                                        append("\n· …其余略")
                                    }
                                }
                        }
                    }
                }
            } ?: "导入失败：读不到所选文件"
        }
    }

    // 预设/自定义/归零从外部换曲线时同步进来；拖动中以手指为准，不被回流打断
    LaunchedEffect(gains) {
        dragging.takeUnless { it }?.let { localGains = gains.copyOf() }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                // ---- 顶栏：关闭 / 标题 / 启用开关 / 完成（全胶囊）----
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "关闭均衡器")
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("31 段均衡", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = when {
                                dragging && activeBand != null -> {
                                    val band = activeBand!!
                                    "${formatBandHz(EQ_BAND_HZ.getOrElse(band) { 0 })}Hz · " +
                                        formatDb(localGains.getOrElse(band) { 0f })
                                }
                                enabled -> "C 层工作中 · 横滑绘制曲线"
                                else -> "已旁路 · 拖动自动启用"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = onEnabled)
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onClose),
                    ) {
                        Text(
                            "完成",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }

                // ---- 预设胶囊行：内置 + 自定义 + 存当前 ----
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EqPreset.entries.filter { it != EqPreset.OFF }.forEach { item ->
                        FilterChip(
                            selected = preset == item && customName == null,
                            onClick = { onPreset(item) },
                            label = { Text(item.label) },
                        )
                    }
                    customPresets.forEach { curve ->
                        FilterChip(
                            selected = customName == curve.name,
                            onClick = { onCustomApplied(curve.name) },
                            label = { Text(curve.name) },
                            trailingIcon = {
                                Text(
                                    text = "×",
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier
                                        .padding(horizontal = 4.dp)
                                        .clickable { deleteCandidate = curve.name },
                                )
                            },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = { saveDialogOpen = true },
                        label = { Text("存当前曲线") },
                    )
                }

                // ---- 绘制画布：占满剩余高度 ----
                EqDrawCanvas(
                    gains = localGains,
                    enabled = enabled,
                    activeBand = activeBand,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(top = 6.dp),
                    onLocalStroke = { next, band ->
                        localGains = next
                        activeBand = band
                        dragging = true
                    },
                    onDispatchStroke = { next, commit ->
                        onGainsChanged(next.copyOf(), commit)
                    },
                    onStrokeEnd = {
                        dragging = false
                        activeBand = null
                    },
                )

                // ---- 底栏：提示 + 预设文件导入/导出 + 全部归零胶囊 ----
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "横滑一划成线 · 双击单段归零",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        runCatching {
                            importLauncher.launch(
                                arrayOf("application/json", "text/plain", "*/*"),
                            )
                        }.onFailure {
                            fileMessage = "这台设备没有可用的文件选择器"
                        }
                    }) { Text("导入预设") }
                    TextButton(onClick = {
                        runCatching {
                            exportLauncher.launch("yieyu-eq-presets.json")
                        }.onFailure {
                            fileMessage = "这台设备没有可用的文件选择器"
                        }
                    }) { Text("导出预设") }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.clickable(onClick = onResetGains),
                    ) {
                        Text(
                            "全部归零",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }

    if (saveDialogOpen) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { saveDialogOpen = false },
            title = { Text("存当前曲线") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("曲线名称") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        onSaveCustom(name.trim())
                        saveDialogOpen = false
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { saveDialogOpen = false }) { Text("算了") }
            },
        )
    }

    fileMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { fileMessage = null },
            title = { Text("EQ 预设文件") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { fileMessage = null }) { Text("知道了") }
            },
        )
    }

    deleteCandidate?.let { name ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("删除「$name」") },
            text = { Text("只删这条存下来的曲线，当前的 31 段设置不会跟着变。") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteCustom(name)
                    deleteCandidate = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("算了") }
            },
        )
    }
}

/** 胶囊频段画布：每段一条胶囊轨道 + 胶囊填充 + 胶囊把手，曲线叠在上面。手势整块接管：按下即定位到手指、移动插值扫过频段、
 * 抬起提交。 */
@Composable
private fun EqDrawCanvas(
    gains: FloatArray,
    enabled: Boolean,
    activeBand: Int?,
    modifier: Modifier = Modifier,
    /** 每帧本地绘制（同帧跟手，不下发） */
    onLocalStroke: (next: FloatArray, activeBand: Int) -> Unit,
    /** 节流下发引擎；commit=true 为松手落盘 */
    onDispatchStroke: (next: FloatArray, commit: Boolean) -> Unit,
    onStrokeEnd: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val measurer = rememberTextMeasurer()
    var lastSentMs by remember { mutableLongStateOf(0L) }
    // pointerInput(Unit) 不重启：手势块里读的必须是最新曲线/回调，
    // 否则点完预设再划，第一笔会从旧曲线开始把预设抹掉
    val gainsState = rememberUpdatedState(gains)
    val onLocalState = rememberUpdatedState(onLocalStroke)
    val onDispatchState = rememberUpdatedState(onDispatchStroke)
    val onEndState = rememberUpdatedState(onStrokeEnd)

    BoxWithConstraints(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .alpha(listOf(0.45f, 1f)[enabled.compareTo(false)])
                .pointerInput(Unit) {
                    val padL = EQ_PAD_LEFT.toPx()
                    val padR = EQ_PAD_RIGHT.toPx()
                    val padT = EQ_PAD_TOP.toPx()
                    val padB = EQ_PAD_BOTTOM.toPx()
                    val plotW = (size.width - padL - padR).coerceAtLeast(1f)
                    val plotH = (size.height - padT - padB).coerceAtLeast(1f)
                    var lastTapUpMs = 0L
                    var lastTapPos = Offset.Zero
                    var lastTapWasShort = false
                    var snappedToZero = false

                    fun indexFloatAt(x: Float) = eqIndexFloatAt(x, padL, plotW, EQ_BAND_HZ.size)
                    fun dbAt(y: Float) = eqDbAt(y, padT, plotH)

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val downMs = down.uptimeMillis
                        val isDoubleTap = lastTapWasShort &&
                            downMs - lastTapUpMs in 1..320 &&
                            (down.position - lastTapPos).getDistance() < 56.dp.toPx()

                        isDoubleTap.takeIf { it }?.let {
                            // 双击单段归零：直接提交，剩余手势吞掉
                            val band = indexFloatAt(down.position.x).roundToInt()
                                .coerceIn(0, EQ_BAND_HZ.lastIndex)
                            val next = gainsState.value.copyOf()
                            band.takeIf { it in next.indices }
                                ?.let { next[it] = 0f }
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLocalState.value(next, band)
                            onDispatchState.value(next, true)
                            var up = down
                            while (up.pressed) {
                                up = awaitPointerEvent().changes
                                    .firstOrNull { it.id == down.id } ?: break
                                up.consume()
                            }
                            lastTapWasShort = false
                            onEndState.value()
                            return@awaitEachGesture
                        }

                        // 按下即跟手：当前段跳到手指高度（绘制式 EQ 的标准手感）
                        var prevIndex = indexFloatAt(down.position.x)
                        var prevDb = dbAt(down.position.y)
                        var current = gainsState.value.copyOf()
                        var band = eqApplyStroke(current, prevIndex, prevDb, prevIndex, prevDb)
                        snappedToZero = current.getOrElse(band) { 0f } == 0f
                        onLocalState.value(current, band)
                        onDispatchState.value(current, false)
                        lastSentMs = downMs

                        var totalMove = 0f
                        var lastPos = down.position
                        var change = down
                        while (change.pressed) {
                            val event = awaitPointerEvent()
                            change = event.changes.firstOrNull { it.id == down.id } ?: break
                            // 松手那一帧不消费不处理，循环条件随即退出
                            change.pressed.takeIf { it }?.let pressedBody@{
                                change.consume()
                                totalMove += (change.position - lastPos).getDistance()
                                lastPos = change.position
                                val idx = indexFloatAt(change.position.x)
                                val db = dbAt(change.position.y)
                                (idx == prevIndex && db == prevDb)
                                    .takeIf { it }?.let { return@pressedBody }
                                val next = current.copyOf()
                                band = eqApplyStroke(next, prevIndex, prevDb, idx, db)
                                current = next
                                prevIndex = idx
                                prevDb = db
                                // 吸到 0dB 给一记触感，盲调也知道过中线了
                                val atZero = current.getOrElse(band) { 0f } == 0f
                                (atZero && !snappedToZero).takeIf { it }?.let {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                snappedToZero = atZero
                                // 画布本地同帧跟随；下发引擎节流到约 30fps，抬起必发
                                onLocalState.value(current, band)
                                (change.uptimeMillis - lastSentMs >= 32L)
                                    .takeIf { it }?.let {
                                        lastSentMs = change.uptimeMillis
                                        onDispatchState.value(current, false)
                                    }
                            }
                        }
                        val upMs = change.uptimeMillis
                        lastTapWasShort = upMs - downMs < 220 && totalMove < 14.dp.toPx()
                        lastTapUpMs = upMs
                        lastTapPos = down.position
                        // 松手提交落盘，数值停在手指最后位置，不回弹
                        onLocalState.value(current, band)
                        onDispatchState.value(current, true)
                        onEndState.value()
                    }
                },
        ) {
            val padL = EQ_PAD_LEFT.toPx()
            val padR = EQ_PAD_RIGHT.toPx()
            val padT = EQ_PAD_TOP.toPx()
            val padB = EQ_PAD_BOTTOM.toPx()
            val plotW = (size.width - padL - padR).coerceAtLeast(1f)
            val plotH = (size.height - padT - padB).coerceAtLeast(1f)
            val bandW = plotW / EQ_BAND_HZ.size
            val midY = padT + plotH / 2f
            fun xAt(index: Int) = padL + (index + 0.5f) * bandW
            fun yAt(db: Float) = midY - db.coerceIn(EQ_MIN_DB, EQ_MAX_DB) / EQ_MAX_DB * (plotH / 2f)

            // dB 网格 + 左侧标尺
            val labelStyle = TextStyle(fontSize = 10.sp, color = onSurfaceVariant)
            listOf(12f, 6f, 0f, -6f, -12f).forEach { db ->
                val y = yAt(db)
                drawLine(
                    color = onSurfaceVariant.copy(
                        alpha = listOf(0.18f, 0.55f)[(db == 0f).compareTo(false)],
                    ),
                    start = Offset(padL, y),
                    end = Offset(padL + plotW, y),
                    strokeWidth = listOf(1f, 1.6f)[(db == 0f).compareTo(false)],
                )
                val text = listOf("", "+")[(db > 0f).compareTo(false)] +
                    db.toInt()
                val measured = measurer.measure(text, labelStyle)
                drawText(
                    textMeasurer = measurer,
                    text = text,
                    style = labelStyle,
                    topLeft = Offset(
                        padL - measured.size.width - 6.dp.toPx(),
                        y - measured.size.height / 2f,
                    ),
                )
            }

            // 胶囊轨道 + 胶囊填充 + 胶囊把手
            val trackW = minOf(bandW * 0.62f, 14.dp.toPx())
            gains.forEachIndexed { index, db ->
                val cx = xAt(index)
                val active = index == activeBand
                drawRoundRect(
                    color = trackColor.copy(
                        alpha = listOf(0.55f, 0.95f)[active.compareTo(false)],
                    ),
                    topLeft = Offset(cx - trackW / 2f, padT),
                    size = Size(trackW, plotH),
                    cornerRadius = CornerRadius(trackW / 2f, trackW / 2f),
                )
                val valueY = yAt(db)
                val fillHeight = maxOf(abs(valueY - midY), trackW)
                // 接近 0dB 时胶囊以中线为中心，不偏到一侧
                val fillTop = (abs(valueY - midY) < trackW).takeIf { it }
                    ?.let { (valueY + midY) / 2f - trackW / 2f }
                    ?: minOf(valueY, midY)
                drawRoundRect(
                    color = listOf(secondary, primary)
                        [(db >= 0f).compareTo(false)]
                        .copy(
                            alpha = listOf(0.72f, 1f)[active.compareTo(false)],
                        ),
                    topLeft = Offset(cx - trackW / 2f, fillTop),
                    size = Size(trackW, fillHeight),
                    cornerRadius = CornerRadius(trackW / 2f, trackW / 2f),
                )
                val handleW = minOf(
                    bandW * 0.94f,
                    listOf(18.dp, 22.dp)[active.compareTo(false)].toPx(),
                )
                val handleH = listOf(9.dp, 12.dp)[active.compareTo(false)]
                    .toPx()
                drawRoundRect(
                    color = listOf(primary.copy(alpha = 0.9f), primary)
                        [active.compareTo(false)],
                    topLeft = Offset(cx - handleW / 2f, valueY - handleH / 2f),
                    size = Size(handleW, handleH),
                    cornerRadius = CornerRadius(handleH / 2f, handleH / 2f),
                )
                active.takeIf { it }?.let {
                    drawCircle(color = Color.White, radius = 2.6.dp.toPx(), center = Offset(cx, valueY))
                }
            }

            // 平滑曲线叠加（一眼看形状）
            gains.takeIf { it.isNotEmpty() }?.let {
                val points = gains.mapIndexed { index, db -> Offset(xAt(index), yAt(db)) }
                val fill = Path().apply {
                    moveTo(points.first().x, midY)
                    lineTo(points.first().x, points.first().y)
                    for (i in 1 until points.size) {
                        val prev = points[i - 1]
                        val cur = points[i]
                        quadraticTo(prev.x, prev.y, (prev.x + cur.x) / 2f, (prev.y + cur.y) / 2f)
                    }
                    lineTo(points.last().x, points.last().y)
                    lineTo(points.last().x, midY)
                    close()
                }
                drawPath(fill, color = primary.copy(alpha = 0.10f))
                val stroke = Path().apply {
                    moveTo(points.first().x, points.first().y)
                    for (i in 1 until points.size) {
                        val prev = points[i - 1]
                        val cur = points[i]
                        quadraticTo(prev.x, prev.y, (prev.x + cur.x) / 2f, (prev.y + cur.y) / 2f)
                    }
                    lineTo(points.last().x, points.last().y)
                }
                drawPath(
                    stroke,
                    color = primary.copy(alpha = 0.85f),
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // 频率标尺（抽稀标注，31 个全标会挤成一团）
            listOf(0, 5, 9, 12, 15, 17, 20, 23, 26, 30).forEach { index ->
                val text = formatBandHz(EQ_BAND_HZ[index])
                val measured = measurer.measure(text, labelStyle)
                val x = (xAt(index) - measured.size.width / 2f)
                    .coerceIn(padL, padL + plotW - measured.size.width)
                drawText(
                    textMeasurer = measurer,
                    text = text,
                    style = labelStyle,
                    topLeft = Offset(x, padT + plotH + 5.dp.toPx()),
                )
            }
        }

        // 数值气泡跟随当前段（胶囊形）
        activeBand?.takeIf { it in gains.indices }?.let { band ->
            val bandWdp = (maxWidth - EQ_PAD_LEFT - EQ_PAD_RIGHT) / EQ_BAND_HZ.size
            val centerX = EQ_PAD_LEFT + bandWdp * (band + 0.5f)
            val plotHdp = maxHeight - EQ_PAD_TOP - EQ_PAD_BOTTOM
            val valueY = EQ_PAD_TOP + plotHdp * (0.5f - gains[band].coerceIn(EQ_MIN_DB, EQ_MAX_DB) / 24f)
            val bubbleX = (centerX - 38.dp).coerceIn(0.dp, maxWidth - 76.dp)
            val bubbleY = listOf(valueY + 22.dp, valueY - 46.dp)
                [(valueY > 58.dp).compareTo(false)]
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.primary,
                shadowElevation = 4.dp,
                modifier = Modifier.offset(x = bubbleX, y = bubbleY),
            ) {
                Text(
                    text = "${formatBandHz(EQ_BAND_HZ[band])}Hz ${formatDb(gains[band])}",
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** x 像素 → 频段浮点位置（0 = 第一段中心，30 = 最后一段中心） */
internal fun eqIndexFloatAt(x: Float, plotLeft: Float, plotWidth: Float, bands: Int): Float {
    (bands <= 1 || plotWidth <= 0f).takeIf { it }?.let { return 0f }
    val bandW = plotWidth / bands
    return ((x - plotLeft) / bandW - 0.5f).coerceIn(0f, (bands - 1).toFloat())
}

/** y 像素 → dB（绘图区上下沿 = ±12dB），中线附近吸附 0 */
internal fun eqDbAt(y: Float, plotTop: Float, plotHeight: Float): Float {
    plotHeight.takeIf { it <= 0f }?.let { return 0f }
    val mid = plotTop + plotHeight / 2f
    val db = (mid - y) / (plotHeight / 2f) * EQ_MAX_DB
    return eqSnapDb(db.coerceIn(EQ_MIN_DB, EQ_MAX_DB))
}

internal fun eqSnapDb(db: Float): Float =
    db.takeUnless { abs(it) < EQ_ZERO_SNAP_DB } ?: 0f

/** 把一笔从 (fromIndex, fromDb) 到 (toIndex, toDb) 的轨迹写进 [gains]：
 * 扫过的每段按轨迹线性插值（一划成线，不跳格），返回当前段下标。 */
internal fun eqApplyStroke(
    gains: FloatArray,
    fromIndex: Float,
    fromDb: Float,
    toIndex: Float,
    toDb: Float,
): Int {
    gains.takeIf { it.isEmpty() }?.let { return 0 }
    val lo = minOf(fromIndex, toIndex)
    val hi = maxOf(fromIndex, toIndex)
    val span = toIndex - fromIndex
    val indices = sortedSetOf(
        fromIndex.roundToInt().coerceIn(0, gains.lastIndex),
        toIndex.roundToInt().coerceIn(0, gains.lastIndex),
    )
    var i = ceil(lo).toInt()
    while (i <= floor(hi).toInt()) {
        i.takeIf { it in gains.indices }?.let { indices += it }
        i++
    }
    for (index in indices) {
        val fraction = span.takeIf { abs(it) < 0.001f }?.let { 1f }
            ?: ((index - fromIndex) / span).coerceIn(0f, 1f)
        val db = fromDb + (toDb - fromDb) * fraction
        gains[index] = eqSnapDb(db.coerceIn(EQ_MIN_DB, EQ_MAX_DB))
    }
    return toIndex.roundToInt().coerceIn(0, gains.lastIndex)
}

private fun formatDb(db: Float): String =
    String.format(Locale.US, "%+.1fdB", db)

/** 20 → "20"，1000 → "1k"，16000 → "16k" */
internal fun formatBandHz(hz: Int): String = when {
    hz >= 1000 -> (hz / 1000f).toString().removeSuffix(".0") + "k"
    else -> hz.toString()
}
