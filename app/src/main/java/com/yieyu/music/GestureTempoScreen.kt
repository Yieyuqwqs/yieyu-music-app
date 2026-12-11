package com.yieyu.music

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.ShakeSensitivity
import com.yieyu.core.domain.model.TempoRampPlan
import com.yieyu.core.domain.model.WaveDirection
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * A 线设置板块的依赖汇合点：摇一摇 / 耳机断开续播 / 隔空手势 /
 * 变速训练各自控制器汇到「专注、空间与统计」页的大板块里，
 * 与敲击切歌同层级。全部默认关，能力边界如实标注。
 */
@HiltViewModel
class GestureTempoViewModel @Inject constructor(
    val prefs: GesturePrefs,
    val shake: ShakeSkipController,
    val ear: EarPresenceController,
    val air: AirGestureController,
    val tempo: TempoRampController,
) : ViewModel()

// ------------------------------------------------------------------ 摇一摇

@Composable
internal fun ShakeSkipSection(viewModel: GestureTempoViewModel) {
    val settings by viewModel.prefs.state.collectAsStateWithLifecycle()
    val shakeState by viewModel.shake.state.collectAsStateWithLifecycle()
    if (!shakeState.sensorAvailable) {
        SettingsNote("这台设备没有加速度传感器，摇一摇切歌不可用。")
        return
    }
    SettingsToggleRow(
        title = "摇一摇切歌",
        hint = "握住手机左右摇动切到下一首（队列要有下一首）；默认关，关时不占用传感器",
        checked = settings.shakeEnabled,
        onChange = { on -> viewModel.prefs.update { it.copy(shakeEnabled = on) } },
    )
    if (settings.shakeEnabled) {
        SettingsSectionTitle("灵敏度")
        CapsuleSegmented(
            options = ShakeSensitivity.entries.map { it.label },
            selectedIndex = settings.shakeSensitivity.ordinal,
            onSelect = { index ->
                viewModel.prefs.update {
                    it.copy(shakeSensitivity = ShakeSensitivity.entries[index])
                }
            },
        )
        SettingsNote(
            "防误触：要往复摇三下（方向交替）才算，走路的摆动幅度不够、" +
                "放桌子只有一个顿挫，都不会误切。摇不动就调高灵敏度，" +
                "容易误切就调低。本次已摇切 ${shakeState.triggeredCount} 次。",
        )
    }
}

// ------------------------------------------------------- 耳机断开暂停/续播

@Composable
internal fun EarPresenceSection(viewModel: GestureTempoViewModel) {
    val settings by viewModel.prefs.state.collectAsStateWithLifecycle()
    val earState by viewModel.ear.state.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = "耳机断开暂停 · 重连续播",
        hint = "耳机断开/入盒/拔线自动暂停，重新连接自动续播；默认关",
        checked = settings.earPresenceEnabled,
        onChange = { on ->
            viewModel.prefs.update { it.copy(earPresenceEnabled = on) }
        },
    )
    if (settings.earPresenceEnabled) {
        SettingsInfoRow(
            "当前耳机路由",
            when (earState.headsetPresent) {
                true -> "耳机已连接"
                false -> "未检测到耳机"
                null -> "检测中…"
            },
        )
        if (earState.autoPaused) {
            SettingsNote("已因耳机断开自动暂停，耳机重新连接后会自动续播（10 分钟内）。")
        }
        earState.lastEvent?.let { SettingsNote(it) }
    }
    SettingsNote(
        "如实说明：Android 不向应用开放通用蓝牙耳机的「真入耳」信号，" +
            "摘下一只但保持连接时本应用感知不到（部分耳机摘下会自己发暂停指令，" +
            "那条链本来就通）。这里用的是系统真实可得的音频路由在位信号：" +
            "断开/入盒/拔线暂停、重连续播。蓝牙音箱系统分不清——在蓝牙场景里" +
            "把设备归类为音箱后，它就不会被当成耳机。手动暂停/播放后不会擅自续播。",
    )
}

// ---------------------------------------------------------------- 隔空手势

@Composable
internal fun AirGestureSection(viewModel: GestureTempoViewModel) {
    val settings by viewModel.prefs.state.collectAsStateWithLifecycle()
    val airState by viewModel.air.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var permissionDenied by remember { mutableStateOf(false) }
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        permissionDenied = !granted
        if (!granted) {
            viewModel.prefs.update { it.copy(airGestureEnabled = false) }
        }
    }

    LaunchedEffect(Unit) { viewModel.air.probeCamera() }

    // 相机只在本板块展开停留时运行：收起/退页即释放（DisposableEffect）
    val shouldRun = settings.airGestureEnabled && hasPermission
    DisposableEffect(shouldRun) {
        if (shouldRun) viewModel.air.start()
        onDispose { viewModel.air.stop() }
    }

    if (airState.cameraAvailable == false) {
        SettingsNote("这台设备没有可用的前置摄像头，隔空手势不可用。")
        return
    }
    SettingsToggleRow(
        title = "隔空挥手切歌",
        hint = "在前摄前向右挥下一首、向左挥上一首；默认关，只在本板块展开时开相机",
        checked = settings.airGestureEnabled,
        onChange = { on ->
            if (on && !hasPermission) {
                permissionLauncher.launch(Manifest.permission.CAMERA)
            }
            viewModel.prefs.update { it.copy(airGestureEnabled = on) }
        },
    )
    if (permissionDenied && !hasPermission) {
        SettingsNote("摄像头权限被拒绝，隔空手势用不了；其他功能不受影响。")
        TextButton(onClick = {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            }
        }) { Text("去系统设置授权") }
    }
    if (settings.airGestureEnabled && hasPermission) {
        SettingsInfoRow(
            "相机状态",
            if (airState.running) "运行中（低分辨率帧差判定）" else "启动中…",
        )
        SettingsInfoRow(
            "镜头动静",
            when {
                airState.motionFraction > 0.55f -> "画面变化太大（光线/晃动），已忽略"
                airState.motionFraction > 0.008f -> "检测到移动"
                else -> "静止"
            },
        )
        airState.error?.let { SettingsNote(it) }
        SettingsNote(
            "用法：手机放稳、镜头对着你，手掌在镜头前约 20–50cm 处" +
                "干脆地从一侧挥到另一侧。光线太暗、背景有人走动时可能判不出，" +
                "这是帧差算法的真实边界，不会假装识别。收起本板块或离开页面" +
                "相机立即释放；帧只在内存里算，不保存不上传。本次已挥切 " +
                "${airState.triggeredCount} 次" +
                when (airState.lastDirection) {
                    WaveDirection.LEFT_TO_RIGHT -> "（最近一次：向右挥）"
                    WaveDirection.RIGHT_TO_LEFT -> "（最近一次：向左挥）"
                    null -> ""
                } + "。",
        )
    }
}

// ---------------------------------------------------------------- 变速训练

@Composable
internal fun TempoRampSection(viewModel: GestureTempoViewModel) {
    val settings by viewModel.prefs.state.collectAsStateWithLifecycle()
    val tempoState by viewModel.tempo.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current

    var fromDraft by rememberSaveable(settings.tempoFromSpeed) {
        mutableStateOf(settings.tempoFromSpeed)
    }
    var toDraft by rememberSaveable(settings.tempoToSpeed) {
        mutableStateOf(settings.tempoToSpeed)
    }

    SettingsNote(
        "设定起始/目标速度与时长，播放速度平滑渐变（保调），到点保持目标速度。" +
            "练琴练舞从慢到快跟拍用；训练中手动改倍速会自动接管并取消训练。",
    )
    if (tempoState.running) {
        val plan = tempoState.plan
        Text(
            text = formatSpeed(tempoState.currentSpeed),
            style = MaterialTheme.typography.displaySmall,
            color = tokens.onBackground,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(50))
                .background(tokens.glassTint.copy(alpha = 0.35f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(tempoState.progress.coerceIn(0f, 1f))
                    .height(8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(tokens.accent),
            )
        }
        SettingsInfoRow(
            "训练进度",
            buildString {
                if (plan != null) {
                    append(
                        "${formatSpeed(plan.fromSpeed)} → " +
                            "${formatSpeed(plan.toSpeed)} · ",
                    )
                }
                val remainingSeconds = (tempoState.remainingMs / 1_000L).toInt()
                append(
                    "剩余 %d:%02d".format(
                        remainingSeconds / 60,
                        remainingSeconds % 60,
                    ),
                )
            },
        )
        OutlinedButton(onClick = { viewModel.tempo.cancel() }) {
            Text("取消训练（恢复原倍速）")
        }
    } else {
        SettingsSectionTitle("起始速度 ${formatSpeed(fromDraft)}")
        CapsuleSlider(
            value = fromDraft,
            onValueChange = { fromDraft = (it * 20).roundToInt() / 20f },
            onValueChangeFinished = {
                viewModel.prefs.update { it.copy(tempoFromSpeed = fromDraft) }
            },
            valueRange = TempoRampPlan.MIN_SPEED..TempoRampPlan.MAX_SPEED,
        )
        SettingsSectionTitle("目标速度 ${formatSpeed(toDraft)}")
        CapsuleSlider(
            value = toDraft,
            onValueChange = { toDraft = (it * 20).roundToInt() / 20f },
            onValueChangeFinished = {
                viewModel.prefs.update { it.copy(tempoToSpeed = toDraft) }
            },
            valueRange = TempoRampPlan.MIN_SPEED..TempoRampPlan.MAX_SPEED,
        )
        SettingsSectionTitle("渐变时长")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TempoRampPlan.DURATION_OPTIONS_MINUTES.take(3).forEach { minutes ->
                CapsuleChip(
                    selected = settings.tempoDurationMinutes == minutes,
                    onClick = {
                        viewModel.prefs.update {
                            it.copy(tempoDurationMinutes = minutes)
                        }
                    },
                ) { Text("$minutes 分钟") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TempoRampPlan.DURATION_OPTIONS_MINUTES.drop(3).forEach { minutes ->
                CapsuleChip(
                    selected = settings.tempoDurationMinutes == minutes,
                    onClick = {
                        viewModel.prefs.update {
                            it.copy(tempoDurationMinutes = minutes)
                        }
                    },
                ) { Text("$minutes 分钟") }
            }
        }
        if (fromDraft == toDraft) {
            SettingsNote("起始与目标速度相同，训练会全程保持这个速度——想渐变就把两者拉开。")
        }
        Button(onClick = {
            viewModel.prefs.update {
                it.copy(tempoFromSpeed = fromDraft, tempoToSpeed = toDraft)
            }
            viewModel.tempo.start(
                settings.copy(
                    tempoFromSpeed = fromDraft,
                    tempoToSpeed = toDraft,
                ).tempoPlan(),
            )
        }) { Text("开始变速训练") }
    }
    tempoState.message?.let { SettingsNote(it) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SettingsNote("到点后保持目标速度并保存为当前倍速；取消则恢复训练前倍速。")
    }
}
