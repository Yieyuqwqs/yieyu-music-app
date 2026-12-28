package com.yieyu.music

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.yieyu.core.player.service.ChannelGuard
import com.yieyu.core.player.service.YieyuMediaNotificationProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yieyu.core.customsource.di.CustomSourceEntryPoint
import com.yieyu.core.customsource.ui.CustomSourceSettingsPage
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DownloadNameTemplate
import com.yieyu.core.domain.util.RomBackgroundGuide
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.CapsuleRadio
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.highlightClickable
import androidx.compose.foundation.clickable
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.EntryPointAccessors
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.tr
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsToggleRow
import com.yieyu.core.ui.SettingsTechField
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.settingsErrorMessage
import com.yieyu.core.player.LocalSong
import com.yieyu.core.player.LocalMusicViewModel
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle
import com.yieyu.core.domain.util.readBytesCapped


/** 解析优先级：三通道拖拽排序 + 各自开关，松手落盘（AppPrefs.resolveOrder），
 * 下一首解析立即按新顺序走。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ResolvePrioritySection(
    gatewayContent: @Composable () -> Unit,
) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.toPx() }
    val fallbackRowPx = with(density) { 96.dp.toPx() }

    // 拖拽期状态用显式 State 持有：手势回调在 pointerInput 里读
    // .value 永远是最新值，不被组合期捕获的旧值坑
    // 默认展开夜雨解析：第一屏就看到内置服务与自定义网关字段，不藏在按钮后面
    val expandedState = remember { mutableStateOf<ResolveChannel?>(ResolveChannel.GATEWAY) }
    val draggingState = remember { mutableStateOf<ResolveChannel?>(null) }
    val dragOffsetState = remember { mutableFloatStateOf(0f) }
    val previewOrderState = remember { mutableStateOf(appPrefs.resolveOrder) }
    val rowHeights = remember { mutableStateMapOf<ResolveChannel, Int>() }

    val dragging = draggingState.value
    val displayOrder = previewOrderState.value.takeIf { dragging != null } ?: appPrefs.resolveOrder
    fun rowHeightPx(channel: ResolveChannel): Float =
        rowHeights[channel]?.toFloat() ?: fallbackRowPx
    // 各槽位顶（按展示序累计行高 + 间距）
    val slotTops = displayOrder.runningFold(0f) { acc, channel ->
        acc + rowHeightPx(channel) + gapPx
    }.dropLast(1)
    val totalHeightPx = displayOrder.sumOf { rowHeightPx(it).toDouble() }.toFloat() +
        gapPx * (displayOrder.size - 1).coerceAtLeast(0)
    val measured = rowHeights.size >= displayOrder.size

    SettingsNote(
        "按住左侧手柄上下拖动排序，松手保存；开关关掉的通道会被跳过。" +
            "默认顺序下能用的打头（QQ/酷狗/汽水/哔哩/JOOX 直连第一，" +
            "网易云/酷我网关第一），不行串行换网关、再换自定义音源脚本；" +
            "你排过序后就按你排的串行来，成功即停（想让脚本打头就拖它到第一）。" +
            "拖回默认顺序即恢复默认链。" +
            "下载走直连优先、网关兜底，不受这里排序影响。",
    )
    Box(
        Modifier.fillMaxWidth()
            .height(with(density) { totalHeightPx.toDp() }),
    ) {
        displayOrder.forEachIndexed { index, channel ->
            key(channel) {
                val isDragging = dragging == channel
                val animatedTop by animateFloatAsState(
                    targetValue = slotTops[index],
                    animationSpec = tween(durationMillis = 180),
                    label = "resolveSlotTop",
                )
                // 拖动行跟手走原始偏移；邻行动画让位；首帧未量高前
                // 直接落槽位，不播一段无意义的入场滑动
                val topPx = when {
                    isDragging -> slotTops[index] + dragOffsetState.floatValue
                    measured -> animatedTop
                    else -> slotTops[index]
                }
                val meta = resolveChannelMeta(channel)
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .offset { IntOffset(0, topPx.roundToInt()) }
                        .zIndex(1f.takeIf { isDragging } ?: 0f)
                        .onSizeChanged { rowHeights[channel] = it.height }
                        .background(
                            tokens.glassTint.copy(
                                alpha = maxOf(
                                    tokens.glassAlpha,
                                    0.72f.takeIf { isDragging } ?: 0.38f,
                                ),
                            ),
                            YieYuShapes.medium,
                        )
                        .border(
                            width = 1.dp,
                            color = tokens.accent.takeIf { isDragging } ?: tokens.glassBorder,
                            shape = YieYuShapes.medium,
                        )
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 拖动手柄：六点抓握区，整行高可拖
                    Box(
                        modifier = Modifier.size(width = 36.dp, height = 48.dp)
                            .semantics {
                                contentDescription = "拖动排序：${meta.title}，当前第 ${index + 1} 位"
                            }
                            .pointerInput(channel) {
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        previewOrderState.value = AppPrefs.state.value.resolveOrder
                                        dragOffsetState.floatValue = 0f
                                        draggingState.value = channel
                                    },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        var offset = dragOffsetState.floatValue + dragAmount
                                        val order = previewOrderState.value.toMutableList()
                                        var from = order.indexOf(channel)
                                        // 越过邻行中线就交换预览序，并扣掉
                                        // 邻行占位，拖动行始终贴在手指下
                                        while (from < order.lastIndex &&
                                            offset > (rowHeightPx(order[from + 1]) + gapPx) / 2f
                                        ) {
                                            val neighbor = rowHeightPx(order[from + 1]) + gapPx
                                            order[from] = order[from + 1]
                                            order[from + 1] = channel
                                            offset -= neighbor
                                            from++
                                        }
                                        while (from > 0 &&
                                            offset < -(rowHeightPx(order[from - 1]) + gapPx) / 2f
                                        ) {
                                            val neighbor = rowHeightPx(order[from - 1]) + gapPx
                                            order[from] = order[from - 1]
                                            order[from - 1] = channel
                                            offset += neighbor
                                            from--
                                        }
                                        // 钳在列表范围内，不拖出槽位区
                                        val topLimit = order.take(from)
                                            .sumOf { (rowHeightPx(it) + gapPx).toDouble() }
                                            .toFloat()
                                        val bottomLimit = order.drop(from + 1)
                                            .sumOf { (rowHeightPx(it) + gapPx).toDouble() }
                                            .toFloat()
                                        dragOffsetState.floatValue =
                                            offset.coerceIn(-topLimit, bottomLimit)
                                        previewOrderState.value = order
                                    },
                                    onDragEnd = {
                                        val order = previewOrderState.value
                                        draggingState.value = null
                                        dragOffsetState.floatValue = 0f
                                        (order != AppPrefs.state.value.resolveOrder).takeIf { it }?.let { _ ->
                                            AppPrefs.update { prefs ->
                                                prefs.copy(resolveOrder = order)
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        draggingState.value = null
                                        dragOffsetState.floatValue = 0f
                                        previewOrderState.value = AppPrefs.state.value.resolveOrder
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            repeat(3) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    repeat(2) {
                                        Box(
                                            Modifier.size(4.dp)
                                                .background(
                                                    tokens.accent
                                                        .takeIf { isDragging }
                                                        ?: tokens.onBackgroundVariant,
                                                    CircleShape,
                                                ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${index + 1}. ${meta.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            meta.platforms.forEach { platform ->
                                Text(
                                    text = platform,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tokens.onBackgroundVariant,
                                    modifier = Modifier
                                        .background(
                                            tokens.glassTint.copy(alpha = 0.35f),
                                            YieYuShapes.pill,
                                        )
                                        .border(1.dp, tokens.glassBorder, YieYuShapes.pill)
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    // 上下移：无障碍备选，不拖也能排
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TextButton(
                            onClick = {
                                AppPrefs.update { prefs ->
                                    val order = prefs.resolveOrder.toMutableList()
                                    val i = order.indexOf(channel)
                                    (i > 0).takeIf { it }?.let { _ ->
                                        order[i] = order[i - 1]
                                        order[i - 1] = channel
                                    }
                                    prefs.copy(resolveOrder = order)
                                }
                            },
                            enabled = index > 0 && dragging == null,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.semantics {
                                contentDescription = "上移：${meta.title}"
                            },
                        ) { Text("上移") }
                        TextButton(
                            onClick = {
                                AppPrefs.update { prefs ->
                                    val order = prefs.resolveOrder.toMutableList()
                                    val i = order.indexOf(channel)
                                    (i in 0 until order.lastIndex).takeIf { it }?.let { _ ->
                                        order[i] = order[i + 1]
                                        order[i + 1] = channel
                                    }
                                    prefs.copy(resolveOrder = order)
                                }
                            },
                            enabled = index < displayOrder.lastIndex && dragging == null,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.semantics {
                                contentDescription = "下移：${meta.title}"
                            },
                        ) { Text("下移") }
                    }
                    // 脚本设置展开（网关/自定义源行）：面板在列表下方展开
                    when (channel) {
                        ResolveChannel.DIRECT -> Unit
                        else -> TextButton(
                            onClick = {
                                expandedState.value = when (expandedState.value) {
                                    channel -> null
                                    else -> channel
                                }
                            },
                            contentPadding = PaddingValues(
                                horizontal = 6.dp, vertical = 0.dp,
                            ),
                        ) {
                            Text(
                                resolveExpandButtonLabel(
                                    channel,
                                    expanded = expandedState.value == channel,
                                ),
                            )
                        }
                    }
                    CapsuleSwitch(
                        checked = channel !in appPrefs.resolveDisabled,
                        onCheckedChange = { enabled ->
                            AppPrefs.update { prefs ->
                                prefs.copy(
                                    resolveDisabled =
                                        (prefs.resolveDisabled - channel)
                                            .takeIf { enabled }
                                            ?: (prefs.resolveDisabled + channel),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
    // 展开面板：网关字段 / 自定义源口径（导入入口在下方小节，不重复）
    when (expandedState.value) {
        ResolveChannel.GATEWAY -> gatewayContent()
        ResolveChannel.CUSTOM -> SettingsNote(
            "脚本设置：导入不限、最多同时启用 5 个；多脚本按下方列表优先级" +
                "串行逐个试，成功即停、不并发竞速；沙箱只许联网，" +
                "碰不到账号、文件与设置。导入与开关在下方「自定义源脚本」小节。",
        )
        else -> Unit
    }
    (appPrefs.resolveDisabled.size >= ResolveChannel.entries.size).takeIf { it }?.let { _ ->
        Text(
            text = ALL_RESOLVE_CHANNELS_OFF_WARNING,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** 三通道全关警告：在线歌取不到链是必然结果，当场明说，不让用户对着放不出的歌猜 */
internal const val ALL_RESOLVE_CHANNELS_OFF_WARNING: String =
    "三个解析通道都关了：在线歌曲取不到播放地址（本地/已下载歌曲不受影响）。" +
        "至少打开一个通道才能播在线歌。"
