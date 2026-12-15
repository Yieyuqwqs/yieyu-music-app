package com.yieyu.music

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.AchievementsLogic
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.model.DataUsageSnapshot
import com.yieyu.core.domain.model.FocusLogic
import com.yieyu.core.domain.model.FocusSoundMode
import com.yieyu.core.domain.model.PersonalHrtfLogic
import com.yieyu.core.domain.model.PersonalHrtfProfile
import com.yieyu.core.domain.model.SpatialPlacementLogic
import com.yieyu.core.domain.model.TapSensitivity
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlin.math.roundToInt

/** 「专注、空间与统计」页的依赖汇合点：五个功能各自的控制器/仓库在这里汇到一页，页面本身不持有业务状态。 */
@HiltViewModel
class FocusAndStatsViewModel @Inject constructor(
    val tapSkip: TapSkipController,
    val focus: FocusController,
    val player: MusicPlayer,
    val listeningStats: ListeningStatsRepository,
    val dataUsage: DataUsageRepository,
    val library: LibraryRepository,
) : ViewModel()

/** 大板块 → 小板块：番茄专注 / 敲击切歌 / 耳机续播 / 变速训练 /空间声场 / 听歌成就 / 流量报告，
 * 均为可展开的大板块。 */
@Composable
internal fun FocusAndStatsPage(
    viewModel: FocusAndStatsViewModel = hiltViewModel(),
    gestureViewModel: GestureTempoViewModel = hiltViewModel(),
) {
    var expanded by rememberSaveable { mutableStateOf("focus") }
    // 板块展开表：点已展开的收起（空），点别的展开它
    val toggleSection = { key: String ->
        expanded = listOf(key, "")[(expanded == key).asBit()]
    }

    ExpandableSection(
        title = "番茄专注",
        subtitle = "25/45 分钟计时 · 专注歌单或白噪音 · 结束提醒",
        expanded = expanded == "focus",
        onToggle = { toggleSection("focus") },
    ) { FocusSection(viewModel) }

    ExpandableSection(
        title = "敲击手机切歌",
        subtitle = "双敲手机背面切下一首 · 默认关 · 防误触",
        expanded = expanded == "tap",
        onToggle = { toggleSection("tap") },
    ) { TapSkipSection(viewModel) }

    ExpandableSection(
        title = "耳机断开暂停 · 重连续播",
        subtitle = "断开/入盒暂停 · 重连自动续播 · 默认关",
        expanded = expanded == "ear",
        onToggle = { toggleSection("ear") },
    ) { EarPresenceSection(gestureViewModel) }

    ExpandableSection(
        title = "变速训练",
        subtitle = "起始→目标速度平滑渐变 · 保调 · 到点保持",
        expanded = expanded == "tempo",
        onToggle = { toggleSection("tempo") },
    ) { TempoRampSection(gestureViewModel) }

    ExpandableSection(
        title = "空间声场定位",
        subtitle = "手动定位 · 头部追踪 · 个人 HRTF · 戴耳机效果最明显",
        expanded = expanded == "spatial",
        onToggle = { toggleSection("spatial") },
    ) { SpatialSection(viewModel) }

    ExpandableSection(
        title = "听歌成就",
        subtitle = "连续天数、听满首数、深夜听歌等徽章",
        expanded = expanded == "achievements",
        onToggle = { toggleSection("achievements") },
    ) { AchievementsSection(viewModel) }

    ExpandableSection(
        title = "流量报告",
        subtitle = "各平台真实流量 · 省流量节省 · 按日/月查看",
        expanded = expanded == "data",
        onToggle = { toggleSection("data") },
    ) { DataUsageSection(viewModel) }
}

@Composable
private fun ExpandableSection(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(YieYuShapes.medium)
            .background(tokens.glassTint.copy(alpha = 0.14f))
            .border(1.dp, tokens.glassBorder, YieYuShapes.medium)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggle() }
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = tokens.onBackground,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
            }
            Text(
                listOf("展开", "收起")[expanded.asBit()],
                style = MaterialTheme.typography.labelMedium,
                color = tokens.accent,
            )
        }
        expanded.takeIf { it }?.let {
            Column(
                modifier = Modifier.padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                content()
            }
        }
    }
}

// ---------------------------------------------------------------- 番茄专注

@Composable
private fun FocusSection(viewModel: FocusAndStatsViewModel) {
    val tokens = LocalYieYuTokens.current
    val focusState by viewModel.focus.state.collectAsStateWithLifecycle()
    val library by viewModel.library.snapshot.collectAsStateWithLifecycle()

    var minutes by rememberSaveable { mutableStateOf(focusState.plannedMinutes) }
    var modeName by rememberSaveable { mutableStateOf(focusState.mode.name) }
    val mode = FocusSoundMode.entries.firstOrNull { it.name == modeName }
        ?: FocusSoundMode.WHITE_NOISE
    // 歌单选择："favorites" 或歌单 id
    var playlistKey by rememberSaveable { mutableStateOf("favorites") }
    var startError by remember { mutableStateOf<String?>(null) }

    focusState.running.takeIf { it }?.let {
        val remainingSeconds = (focusState.remainingMs / 1_000L).toInt()
        Text(
            text = "%02d:%02d".format(remainingSeconds / 60, remainingSeconds % 60),
            style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Medium,
            color = tokens.onBackground,
        )
        val plannedMs = focusState.plannedMinutes * 60_000L
        ProgressBar(
            fraction = FocusLogic.progress(
                elapsedMs = plannedMs - focusState.remainingMs,
                plannedMs = plannedMs,
            ),
        )
        SettingsNote(
            "${focusState.plannedMinutes} 分钟 · ${focusState.mode.label}" +
                focusState.soundLabel.takeIf { it.isNotBlank() }
                    ?.let { " · $it" }.orEmpty() +
                " · 已暂停".takeIf { focusState.paused }.orEmpty(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleChip(
                selected = false,
                onClick = {
                    listOf(
                        { viewModel.focus.pause() },
                        { viewModel.focus.resume() },
                    )[focusState.paused.asBit()]()
                },
            ) {
                Text(listOf("暂停", "继续")[focusState.paused.asBit()])
            }
            CapsuleChip(
                selected = false,
                onClick = { viewModel.focus.cancel() },
            ) { Text("提前结束") }
        }
    }
    focusState.running.takeUnless { it }?.let {
        SettingsSectionTitle("专注时长")
        CapsuleSegmented(
            options = FocusLogic.DURATIONS_MINUTES.map { "$it 分钟" },
            selectedIndex = FocusLogic.DURATIONS_MINUTES.indexOf(minutes)
                .coerceAtLeast(0),
            onSelect = { minutes = FocusLogic.DURATIONS_MINUTES[it] },
        )
        SettingsSectionTitle("陪伴声音")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FocusSoundMode.entries.take(3).forEach { entry ->
                CapsuleChip(
                    selected = mode == entry,
                    onClick = { modeName = entry.name },
                ) { Text(entry.label) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FocusSoundMode.entries.drop(3).forEach { entry ->
                CapsuleChip(
                    selected = mode == entry,
                    onClick = { modeName = entry.name },
                ) { Text(entry.label) }
            }
        }
        (mode == FocusSoundMode.PLAYLIST).takeIf { it }?.let {
            SettingsSectionTitle("专注歌单")
            (library.favorites.isEmpty() && library.playlists.isEmpty())
                .takeIf { it }?.let {
                SettingsNote("还没有收藏或自建歌单，先去收藏几首歌再来选。")
            }
            (library.favorites.isNotEmpty() || library.playlists.isNotEmpty())
                .takeIf { it }?.let {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CapsuleChip(
                        selected = playlistKey == "favorites",
                        onClick = { playlistKey = "favorites" },
                        enabled = library.favorites.isNotEmpty(),
                    ) { Text("我的收藏（${library.favorites.size} 首）") }
                }
                library.playlists.forEach { playlist ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CapsuleChip(
                            selected = playlistKey == playlist.id,
                            onClick = { playlistKey = playlist.id },
                            enabled = playlist.songs.isNotEmpty(),
                        ) { Text("${playlist.name}（${playlist.songs.size} 首）") }
                    }
                }
                SettingsNote("开始后从歌单第一首播起，播放顺序跟随你的播放设置。")
            }
        }
        (mode == FocusSoundMode.KEEP_CURRENT).takeIf { it }?.let {
            SettingsNote("不动当前播放，只计时；结束时暂停并提醒。")
        }
        (mode != FocusSoundMode.PLAYLIST &&
            mode != FocusSoundMode.KEEP_CURRENT).takeIf { it }?.let {
            SettingsNote("噪声由本机实时合成，不下载、不占存储；开始时会暂停音乐。")
        }
        startError?.let { SettingsNote(it) }
        CapsuleChip(
            selected = true,
            onClick = {
                val songs = mode.takeIf { it == FocusSoundMode.PLAYLIST }
                    ?.let {
                        (playlistKey == "favorites").takeIf { it }
                            ?.let { library.favorites }
                            ?: library.playlists
                                .firstOrNull { it.id == playlistKey }?.songs
                    }
                val label = when {
                    mode != FocusSoundMode.PLAYLIST -> ""
                    playlistKey == "favorites" -> "我的收藏"
                    else -> library.playlists
                        .firstOrNull { it.id == playlistKey }?.name ?: ""
                }
                val ok = viewModel.focus.startSession(
                    minutes = minutes,
                    mode = mode,
                    songs = songs,
                    soundLabel = label,
                )
                startError = listOf<String?>(
                    "先选一个有歌的歌单再开始。",
                    null,
                )[ok.asBit()]
            },
        ) { Text("开始专注") }
    }

    focusState.lastMessage?.let { message ->
        SettingsNote(message)
    }

    SettingsSectionTitle("专注统计")
    val stats = remember(focusState.records) {
        FocusLogic.stats(focusState.records, recentDayStarts(30))
    }
    SettingsInfoRow("今日专注", formatMinutes(stats.todayFocusedMs))
    SettingsInfoRow("近 7 天", formatMinutes(stats.weekFocusedMs))
    SettingsInfoRow(
        "累计",
        "${formatMinutes(stats.totalFocusedMs)} · 完成 ${stats.completedSessions} 次" +
            "（共 ${stats.totalSessions} 次）",
    )
    SettingsInfoRow("连续专注", "${stats.streakDays} 天")
    SettingsNote("提前结束的时长也照记；连续天数按每天至少专注 5 分钟算。")
}

// ---------------------------------------------------------------- 敲击切歌

@Composable
private fun TapSkipSection(viewModel: FocusAndStatsViewModel) {
    val tapState by viewModel.tapSkip.state.collectAsStateWithLifecycle()
    if (!tapState.sensorAvailable) {
        SettingsNote("这台设备没有加速度传感器，敲击切歌不可用。")
        return
    }
    SettingsToggleRow(
        title = "双敲切歌",
        hint = "双敲手机背面切到下一首（队列要有下一首）；默认关，关时不占用传感器",
        checked = tapState.enabled,
        onChange = { viewModel.tapSkip.setEnabled(it) },
    )
    SettingsSectionTitle("灵敏度")
    CapsuleSegmented(
        enabled = tapState.enabled,
        options = TapSensitivity.entries.map { it.label },
        selectedIndex = tapState.sensitivity.ordinal,
        onSelect = {
            viewModel.tapSkip.setSensitivity(TapSensitivity.entries[it])
        },
    )
    SettingsNote(
        "防误触：敲前必须安静、双敲方向力度要一致——走路、放桌子、" +
            "掏口袋的晃动不会误切。敲太轻没反应就调高灵敏度，" +
            "容易误切就调低。本次已双敲切歌 ${tapState.triggeredCount} 次。",
    )
}

// ---------------------------------------------------------------- 空间声场

@Composable
private fun SpatialSection(viewModel: FocusAndStatsViewModel) {
    val tokens = LocalYieYuTokens.current
    val playerState by viewModel.player.state.collectAsStateWithLifecycle()
    val enabled = playerState.spatialEnabled
    val x = playerState.spatialX
    val y = playerState.spatialY

    SettingsToggleRow(
        title = "空间声场定位",
        hint = "把声源拖到想要的位置：左右靠声像+双耳时差，前后靠远近与反射",
        checked = enabled,
        onChange = { viewModel.player.setSpatialPlacement(it, x, y) },
    )
    enabled.takeUnless { it }?.let {
        SettingsNote("声场图恒显置灰；打开开关后拖动声源，边拖边听。")
    }

    SettingsNote(
        "当前声源：${SpatialPlacementLogic.describe(x, y)}" +
            "（左右 ${percentText(x)}，前后 ${percentText(y)}）",
    )

    var padWidthPx by remember { mutableStateOf(1) }
    var padHeightPx by remember { mutableStateOf(1) }
    val density = LocalDensity.current
    val dotSize = 34.dp

    fun positionFromOffset(offset: Offset): Pair<Float, Float> {
        val nx = (offset.x / padWidthPx * 2f - 1f).coerceIn(-1f, 1f)
        // 屏幕上方是前方（y 正），下方是脑后（y 负）
        val ny = (1f - offset.y / padHeightPx * 2f).coerceIn(-1f, 1f)
        return nx to ny
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(260.dp)
            .alpha(listOf(0.45f, 1f)[enabled.asBit()])
            .clip(YieYuShapes.medium)
            .background(tokens.glassTint.copy(alpha = 0.16f))
            .border(1.dp, tokens.glassBorder, YieYuShapes.medium)
            .onSizeChanged {
                padWidthPx = it.width.coerceAtLeast(1)
                padHeightPx = it.height.coerceAtLeast(1)
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val (nx, ny) = positionFromOffset(offset)
                    viewModel.player.setSpatialPlacement(enabled, nx, ny)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectDragGestures(
                    onDrag = { change, _ ->
                        change.consume()
                        val (nx, ny) = positionFromOffset(change.position)
                        // 拖动中预览不落盘，松手提交：跟手且不写爆偏好
                        viewModel.player.setSpatialPlacement(
                            enabled, nx, ny, persist = false,
                        )
                    },
                    onDragEnd = {
                        val state = viewModel.player.state.value
                        viewModel.player.setSpatialPlacement(
                            enabled, state.spatialX, state.spatialY, persist = true,
                        )
                    },
                )
            },
    ) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = minOf(size.width, size.height) / 2f
            // 同心圆（距离参考）+ 十字（左右/前后轴）
            listOf(0.33f, 0.66f, 1f).forEach { fraction ->
                drawCircle(
                    color = tokens.glassBorder,
                    radius = maxRadius * fraction,
                    center = center,
                    style = Stroke(width = 1f),
                )
            }
            drawLine(
                tokens.glassBorder,
                Offset(0f, center.y),
                Offset(size.width, center.y),
                strokeWidth = 1f,
            )
            drawLine(
                tokens.glassBorder,
                Offset(center.x, 0f),
                Offset(center.x, size.height),
                strokeWidth = 1f,
            )
            // 头部参考点（圆心）
            drawCircle(tokens.onBackgroundVariant, radius = 6f, center = center)
        }
        Text(
            "前方",
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
        )
        Text(
            "脑后",
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
        )
        Text(
            "左",
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 10.dp),
        )
        Text(
            "右",
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp),
        )
        // 声源点：位置由播放器状态驱动，拖动即跟手
        val dotOffsetX = with(density) {
            ((x + 1f) / 2f * padWidthPx).roundToInt() - dotSize.roundToPx() / 2
        }
        val dotOffsetY = with(density) {
            ((1f - y) / 2f * padHeightPx).roundToInt() - dotSize.roundToPx() / 2
        }
        Box(
            modifier = Modifier
                .offset { IntOffset(dotOffsetX, dotOffsetY) }
                .size(dotSize)
                .clip(CircleShape)
                .background(tokens.accent)
                .border(2.dp, tokens.onAccent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "声",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onAccent,
            )
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CapsuleChip(
            selected = x == 0f && y == 0f,
            enabled = enabled,
            onClick = { viewModel.player.setSpatialPlacement(enabled, 0f, 0f) },
        ) { Text("居中原样") }
        CapsuleChip(
            selected = false,
            enabled = enabled,
            onClick = { viewModel.player.setSpatialPlacement(enabled, -0.8f, 0.4f) },
        ) { Text("左前方") }
        CapsuleChip(
            selected = false,
            enabled = enabled,
            onClick = { viewModel.player.setSpatialPlacement(enabled, 0.8f, 0.4f) },
        ) { Text("右前方") }
        CapsuleChip(
            selected = false,
            enabled = enabled,
            onClick = { viewModel.player.setSpatialPlacement(enabled, 0f, -0.9f) },
        ) { Text("脑后远处") }
    }
    SettingsNote(
        "实现方式：声像 + 双耳时间差（ITD）+ 头影低通 + 早期反射的双耳近似，" +
            "不是 HRTF 卷积。戴耳机方位感最明显；" +
            "居中原样时整段直通、不改变声音。位置会保存，重启恢复。",
    )

    HeadTrackingSubsection(viewModel)
    PersonalHrtfSubsection(viewModel)
}

/** 头部追踪子板块：开关/校准/灵敏度/实时偏航读数（叶子收集偏航流） */
@Composable
private fun HeadTrackingSubsection(viewModel: FocusAndStatsViewModel) {
    val playerState by viewModel.player.state.collectAsStateWithLifecycle()
    SettingsSectionTitle("头部追踪空间音频")
    if (!playerState.headTrackingAvailable) {
        SettingsUnavailableRow(
            "头部追踪",
            "这台设备没有 rotation vector 传感器（陀螺融合姿态），" +
                "头部追踪不可用；手动声场定位不受影响。",
        )
        return
    }
    SettingsToggleRow(
        title = "头部追踪",
        hint = "转头时声源留在原地；默认关，关时传感器注销不耗电",
        checked = playerState.headTrackingEnabled,
        onChange = {
            viewModel.player.setHeadTracking(it, playerState.headTrackingSensitivity)
        },
    )
    (playerState.headTrackingPendingRestore &&
        !playerState.headTrackingEnabled).takeIf { it }?.let {
        SettingsNote("上次开着：重启不自动启动传感器，点开开关即恢复（开启时自动校准）。")
    }
    SettingsNote(
        "用手机的陀螺融合姿态测朝向（50Hz 采样 + 平滑防抖）：手机与头同向转动时" +
            "等价于头追。没开手动定位时声源默认在正前方；开了手动定位，" +
            "拖好的位置是世界锚点，转头时相对方位反向旋转。",
    )
    playerState.headTrackingEnabled.takeIf { it }?.let {
        HeadYawReadout(viewModel)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CapsuleChip(
            selected = false,
            enabled = playerState.headTrackingEnabled,
            onClick = { viewModel.player.calibrateHeadTracking() },
        ) { Text("校准回正") }
    }
    SettingsInfoRow(
        "灵敏度",
        "%.2f×".format(playerState.headTrackingSensitivity),
    )
    CapsuleSlider(
        value = playerState.headTrackingSensitivity,
        onValueChange = {
            viewModel.player.setHeadTracking(playerState.headTrackingEnabled, it)
        },
        valueRange = 0.5f..1.5f,
        enabled = playerState.headTrackingEnabled,
    )
    SettingsNote(
        "1.00× = 转多少声源反转多少；觉得跟不上调高、晃得厉害调低。" +
            "姿态测的是手机朝向：手机放桌上只转头不会跟随，属传感器边界、非故障。",
    )
}

/** 实时偏航读数叶子：单独收集偏航流，50Hz 更新不重组整个板块 */
@Composable
private fun HeadYawReadout(viewModel: FocusAndStatsViewModel) {
    val yaw by viewModel.player.headYawDegrees.collectAsStateWithLifecycle()
    SettingsInfoRow(
        "当前偏航",
        when {
            yaw > 3f -> "向右 %.0f°".format(yaw)
            yaw < -3f -> "向左 %.0f°".format(-yaw)
            else -> "正前方"
        },
    )
}

/** 个人 HRTF 子板块：身体参数滑杆 + 预设 + A/B + 模型派生读数 */
@Composable
private fun PersonalHrtfSubsection(viewModel: FocusAndStatsViewModel) {
    val playerState by viewModel.player.state.collectAsStateWithLifecycle()
    SettingsSectionTitle("个人 HRTF（参数化近似）")
    SettingsToggleRow(
        title = "个人 HRTF",
        hint = "按你的头围/耳廓尺度生成双耳滤波；关时逐字节直通",
        checked = playerState.personalHrtfEnabled,
        onChange = {
            viewModel.player.setPersonalHrtf(
                it,
                playerState.personalHrtfAbPersonal,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
            )
        },
    )
    SettingsNote(
        "这是参数近似模型、非实测 HRTF：没有量过你的耳朵，" +
            "与 Steam Audio 真 HRTF 卷积（SDK 未链入、当前不可用）不是一回事。" +
            "它按统计规律把双耳线索的尺度调到接近你的身体：头围定 ITD 与头影、" +
            "耳高定耳廓凹陷频率、耳宽定凹陷深度。开着时 ITD/头影由它独占，" +
            "不再与空间定位叠两遍。",
    )
    // 滑杆/预设恒显：关时置灰，不藏起来

    SettingsInfoRow(
        "A/B 对比",
        listOf("通用档案", "个人档案")[playerState.personalHrtfAbPersonal.asBit()],
    )
    CapsuleSegmented(
        enabled = playerState.personalHrtfEnabled,
        options = listOf("个人档案", "通用档案"),
        selectedIndex = 1 - playerState.personalHrtfAbPersonal.asBit(),
        onSelect = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled,
                it == 0,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
            )
        },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PersonalHrtfProfile.PRESETS.forEach { (label, preset) ->
            CapsuleChip(
                enabled = playerState.personalHrtfEnabled,
                selected = playerState.personalHrtfAbPersonal &&
                    playerState.personalHrtfHeadCircumferenceCm ==
                    preset.headCircumferenceCm &&
                    playerState.personalHrtfEarHeightMm == preset.earHeightMm &&
                    playerState.personalHrtfEarWidthMm == preset.earWidthMm,
                onClick = {
                    viewModel.player.setPersonalHrtf(
                        playerState.personalHrtfEnabled, true,
                        preset.headCircumferenceCm,
                        preset.earHeightMm,
                        preset.earWidthMm,
                    )
                },
            ) { Text(label) }
        }
    }
    PersonalHrtfSlider(
        enabled = playerState.personalHrtfEnabled,
        label = "头围（眉弓上方绕头一周）",
        valueText = "%.1f cm".format(playerState.personalHrtfHeadCircumferenceCm),
        value = playerState.personalHrtfHeadCircumferenceCm,
        range = PersonalHrtfProfile.MIN_HEAD_CIRCUMFERENCE_CM..
            PersonalHrtfProfile.MAX_HEAD_CIRCUMFERENCE_CM,
        onChange = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true, it,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
                persist = false,
            )
        },
        onFinished = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
            )
        },
    )
    PersonalHrtfSlider(
        enabled = playerState.personalHrtfEnabled,
        label = "耳高（耳廓最高点到耳垂）",
        valueText = "%.0f mm".format(playerState.personalHrtfEarHeightMm),
        value = playerState.personalHrtfEarHeightMm,
        range = PersonalHrtfProfile.MIN_EAR_HEIGHT_MM..
            PersonalHrtfProfile.MAX_EAR_HEIGHT_MM,
        onChange = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true,
                playerState.personalHrtfHeadCircumferenceCm,
                it,
                playerState.personalHrtfEarWidthMm,
                persist = false,
            )
        },
        onFinished = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
            )
        },
    )
    PersonalHrtfSlider(
        enabled = playerState.personalHrtfEnabled,
        label = "耳宽（耳廓最宽处）",
        valueText = "%.0f mm".format(playerState.personalHrtfEarWidthMm),
        value = playerState.personalHrtfEarWidthMm,
        range = PersonalHrtfProfile.MIN_EAR_WIDTH_MM..
            PersonalHrtfProfile.MAX_EAR_WIDTH_MM,
        onChange = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                it,
                persist = false,
            )
        },
        onFinished = {
            viewModel.player.setPersonalHrtf(
                playerState.personalHrtfEnabled, true,
                playerState.personalHrtfHeadCircumferenceCm,
                playerState.personalHrtfEarHeightMm,
                playerState.personalHrtfEarWidthMm,
            )
        },
    )
    // A/B 档案表：下标 = 个人侧 asBit（0 通用 / 1 个人参数）
    val shownProfile = listOf(
        PersonalHrtfProfile.GENERIC,
        PersonalHrtfProfile(
            playerState.personalHrtfHeadCircumferenceCm,
            playerState.personalHrtfEarHeightMm,
            playerState.personalHrtfEarWidthMm,
        ),
    )[playerState.personalHrtfAbPersonal.asBit()]
    SettingsInfoRow(
        "模型派生（当前 A/B 侧）",
        "最大 ITD %.2f ms · 耳廓凹陷 %.1f kHz".format(
            PersonalHrtfLogic.itdMs(shownProfile, (Math.PI / 2).toFloat()),
            PersonalHrtfLogic.pinnaNotchHz(shownProfile) / 1000f,
        ) + " · 通用参数".takeIf { shownProfile.isGeneric }.orEmpty(),
    )
    SettingsNote(
        "量不准先选预设档位，再 A/B 对比个人/通用哪侧方位更稳、音色更自然，" +
            "然后微调滑杆。通用档案开着时仍套用通用模型（不是直通）；" +
            "关掉开关才是逐字节直通。",
    )
}

@Composable
private fun PersonalHrtfSlider(
    enabled: Boolean = true,
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit,
) {
    Column(Modifier.alpha(listOf(0.45f, 1f)[enabled.asBit()])) {
        SettingsInfoRow(label, valueText)
        CapsuleSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
            enabled = enabled,
        )
    }
}

// ---------------------------------------------------------------- 听歌成就

@Composable
private fun AchievementsSection(viewModel: FocusAndStatsViewModel) {
    val tokens = LocalYieYuTokens.current
    val snapshot by viewModel.listeningStats.snapshot.collectAsStateWithLifecycle()
    val badges = remember(snapshot) {
        AchievementsLogic.evaluate(snapshot, recentDayStarts(400))
    }
    val unlockedCount = badges.count { it.unlocked }
    SettingsInfoRow("已解锁", "$unlockedCount / ${badges.size} 枚")
    SettingsNote(
        "全部由本地听歌统计真实派生（有效播放/收听时长/连续天数），" +
            "清空统计成就也会回到未解锁。深夜/清晨时长从本版本起记录，" +
            "之前的历史没有时段数据、不回填。",
    )
    badges.forEach { badge ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        badge.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = tokens.onBackground,
                    )
                    Text(
                        badge.description,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onBackgroundVariant,
                    )
                }
                Text(
                    listOf(
                        "${badge.current} / ${badge.target} ${badge.unit}",
                        "已解锁",
                    )[badge.unlocked.asBit()],
                    style = MaterialTheme.typography.labelMedium,
                    color = listOf(
                        tokens.onBackgroundVariant,
                        tokens.accent,
                    )[badge.unlocked.asBit()],
                )
            }
            ProgressBar(fraction = badge.progress)
        }
    }
}

// ---------------------------------------------------------------- 流量报告

@Composable
private fun DataUsageSection(viewModel: FocusAndStatsViewModel) {
    val tokens = LocalYieYuTokens.current
    val snapshot by viewModel.dataUsage.snapshot.collectAsStateWithLifecycle()
    var period by rememberSaveable { mutableStateOf(0) } // 0 今日 1 近7天 2 本月 3 全部
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }

    val dayStarts = remember { recentDayStarts(400) }
    val todayStart = dayStarts.first()
    val entries = remember(snapshot, period) {
        when (period) {
            0 -> DataUsageLogic.inRange(snapshot, todayStart, todayStart + DAY_MS)
            1 -> DataUsageLogic.inRange(
                snapshot,
                dayStarts.getOrElse(6) { todayStart },
                todayStart + DAY_MS,
            )
            2 -> {
                val (monthStart, nextMonthStart) = currentMonthRange()
                DataUsageLogic.inRange(snapshot, monthStart, nextMonthStart)
            }
            else -> snapshot.entries
        }
    }
    // 时段合计口径只此一处：把时段条目装回快照，用快照的合计属性，
    // 不在界面层另抄三遍 sumOf（口径漂移时只改 domain 一处）
    val periodTotals = DataUsageSnapshot(entries)
    val totalBytes = periodTotals.totalBytes
    val meteredBytes = periodTotals.totalMeteredBytes
    val savedBytes = periodTotals.totalSavedBytesEstimate

    CapsuleSegmented(
        options = listOf("今日", "近 7 天", "本月", "全部"),
        selectedIndex = period,
        onSelect = { period = it },
    )
    SettingsInfoRow("总流量", formatSettingsBytes(totalBytes))
    SettingsInfoRow("其中计费网络", formatSettingsBytes(meteredBytes))
    SettingsInfoRow("省流量估算节省", formatSettingsBytes(savedBytes))
    SettingsNote(
        "节省量是估算：按封顶前后音质的名义码率比推算同一段内容" +
            "原本要走的流量；总流量本身是本地实测字节。",
    )

    SettingsSectionTitle("按平台")
    val byPlatform = DataUsageLogic.byPlatform(entries)
    byPlatform.isEmpty().takeIf { it }?.let {
        SettingsNote("这个时段还没有计量到的流量，播几首歌再回来看。")
    }
    byPlatform.isNotEmpty().takeIf { it }?.let {
        byPlatform.forEach { entry ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        DataUsageLogic.platformLabel(entry.platformKey),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        formatSettingsBytes(entry.bytes),
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.onBackgroundVariant,
                    )
                }
                ProgressBar(
                    fraction = totalBytes.takeIf { it > 0L }
                        ?.let { entry.bytes.toFloat() / it } ?: 0f,
                )
            }
        }
    }

    SettingsSectionTitle("按类别")
    val byCategory = DataUsageLogic.byCategory(entries)
    DataCategory.entries.forEach { category ->
        SettingsInfoRow(
            category.label,
            formatSettingsBytes(byCategory[category] ?: 0L),
        )
    }

    SettingsSectionTitle("近 7 天")
    val byDay = DataUsageLogic.byDay(snapshot.entries)
    val last7 = dayStarts.take(7).reversed()
    val maxDayBytes = last7.maxOfOrNull { byDay[it] ?: 0L } ?: 0L
    Row(
        modifier = Modifier.fillMaxWidth().height(96.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        last7.forEachIndexed { index, dayStart ->
            val bytes = byDay[dayStart] ?: 0L
            val fraction = maxDayBytes.takeIf { it > 0L }
                ?.let { bytes.toFloat() / it } ?: 0f
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Text(
                    bytes.takeIf { it > 0L }
                        ?.let { formatSettingsBytes(it) } ?: "0",
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((56f * fraction).dp.coerceAtLeast(3.dp))
                        .clip(RoundedCornerShape(6.dp))
                        .background(tokens.accent.copy(alpha = 0.75f)),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    listOf("${6 - index}天前", "今天")[
                        (index == last7.lastIndex).asBit()
                    ],
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
            }
        }
    }

    SettingsNote(
        "计量口径：播放按实际读到的流字节（预缓冲/seek 重拉都算，" +
            "本地文件不算）、下载与接口/封面按响应体字节；" +
            "协议开销与界面封面图缓存加载不计，所以会比运营商账单略小。" +
            "播放/下载按实际来源平台归类（换源算实际播的平台），" +
            "接口按域名归类，解析网关等认不出的归「其他/解析服务」。" +
            "从本版本起计量，之前的不回填。",
    )
    TextButton(onClick = { showClearConfirm = true }) {
        Text("清空流量统计")
    }
    showClearConfirm.takeIf { it }?.let {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空流量统计？") },
            text = { Text("将删除全部本地流量计量记录，删了找不回来。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.dataUsage.clear()
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }
}

// ---------------------------------------------------------------- 共用小件

@Composable
private fun ProgressBar(fraction: Float) {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(YieYuShapes.pill)
            .background(tokens.glassTint.copy(alpha = 0.35f)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(8.dp)
                .clip(YieYuShapes.pill)
                .background(tokens.accent),
        )
    }
}

private const val DAY_MS = 86_400_000L

/** 今天、昨天…的本地 00:00 列表（新→旧），按日历逐日退，不用固定毫秒推 */
private fun recentDayStarts(count: Int): List<Long> {
    val calendar = Calendar.getInstance()
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return (0 until count).map {
        val start = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_YEAR, -1)
        start
    }
}

/** 本月 [月初, 下月初) 的本地毫秒范围 */
private fun currentMonthRange(): Pair<Long, Long> {
    val calendar = Calendar.getInstance()
    calendar.set(Calendar.DAY_OF_MONTH, 1)
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    val monthStart = calendar.timeInMillis
    calendar.add(Calendar.MONTH, 1)
    return monthStart to calendar.timeInMillis
}

private fun formatMinutes(ms: Long): String {
    val minutes = ms / 60_000L
    return minutes.takeIf { it < 60L }?.let { "$it 分钟" }
        ?: "${minutes / 60} 小时 ${minutes % 60} 分钟"
}

private fun percentText(value: Float): String {
    val percent = (value * 100).roundToInt()
    return listOf("$percent%", "+$percent%")[(percent > 0).asBit()]
}
