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
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.ShakeSensitivity
import com.yieyu.core.domain.model.TempoRampPlan
import com.yieyu.core.domain.model.WaveDirection
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.roundToInt

/** A 线设置板块的依赖汇合点：摇一摇 / 隔空手势在独立入口页[GestureSkipPage]（设置列表直接可见、
 * 进页开关就在眼前），耳机断开续播 / 变速训练仍在「专注、空间与统计」页的大板块里。 */
@HiltViewModel
class GestureTempoViewModel @Inject constructor(
    val prefs: GesturePrefs,
    val shake: ShakeSkipController,
    val ear: EarPresenceController,
    val air: AirGestureController,
    val tempo: TempoRampController,
) : ViewModel()

/** 「摇一摇与手势切歌」独立入口页：两个开关进页直接可见、不折叠。此前它们埋在「专注、
 * 空间与统计」的折叠板块里（默认展开的是番茄专注），用户没找到入口——功能与开关其实都已接好，缺的是可达性。 */
@Composable
internal fun GestureSkipPage(
    viewModel: GestureTempoViewModel = hiltViewModel(),
) {
    SettingsNote(
        "两个开关都默认关，打开才占用传感器/摄像头；" +
            "关掉立即释放，不在后台常驻。",
    )
    SettingsSectionTitle("摇一摇切歌")
    ShakeSkipSection(viewModel)
    SettingsSectionTitle("前置摄像头隔空挥手切歌")
    AirGestureSection(viewModel)
}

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
    SettingsSectionTitle("灵敏度")
    CapsuleSegmented(
        enabled = settings.shakeEnabled,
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
    settings.earPresenceEnabled.takeIf { it }?.let {
        SettingsInfoRow(
            "当前耳机路由",
            when (earState.headsetPresent) {
                true -> "耳机已连接"
                false -> "未检测到耳机"
                null -> "检测中…"
            },
        )
        earState.autoPaused.takeIf { it }?.let {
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
        // 授权了才真正打开开关；拒绝则保持关，不崩、不影响其他功能
        viewModel.prefs.update { it.copy(airGestureEnabled = granted) }
    }
    // 按需申请：只在用户点开开关/点申请按钮时弹系统框，进页不弹；
    // 启动器本身抛异常也只当拒绝处理，绝不带崩页面
    fun requestCameraPermission() {
        runCatching { permissionLauncher.launch(Manifest.permission.CAMERA) }
            .onFailure {
                permissionDenied = true
                viewModel.prefs.update { it.copy(airGestureEnabled = false) }
            }
    }

    // 从系统设置授权/撤销回来时刷新权限状态，不用重进页面
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            (event == Lifecycle.Event.ON_RESUME).takeIf { it }?.let {
                hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
                // 已授权则清掉拒绝标记，未授权保持原样
                permissionDenied = permissionDenied && !hasPermission
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) { viewModel.air.probeCamera() }

    // 相机只在本页停留时运行：退页/关开关即释放（DisposableEffect）
    val shouldRun = settings.airGestureEnabled && hasPermission
    DisposableEffect(shouldRun) {
        shouldRun.takeIf { it }?.let { viewModel.air.start() }
        onDispose { viewModel.air.stop() }
    }

    if (airState.cameraAvailable == false) {
        SettingsNote("这台设备没有可用的前置摄像头，隔空手势不可用。")
        return
    }
    SettingsToggleRow(
        title = "隔空挥手切歌",
        hint = "在前摄前向右挥下一首、向左挥上一首；默认关，只在本页停留时开相机",
        checked = settings.airGestureEnabled,
        onChange = { on ->
            // 开关动作表：下标 = 要开但没权限 asBit（0 直接写开关 /
            // 1 先申请权限，授权回调里才打开开关；拒绝保持关）
            listOf(
                { viewModel.prefs.update { it.copy(airGestureEnabled = on) } },
                { requestCameraPermission() },
            )[(on && !hasPermission).asBit()]()
        },
    )
    SettingsNote(
        "权限说明：摄像头权限只在你打开上面这个开关时才申请，进页不会弹。" +
            "拒绝不会崩、不会影响播放和其他切歌方式，开关会保持关闭。" +
            "授权后也只在本页停留时开前置摄像头，离开本页立即释放，" +
            "后台/息屏不开相机；画面帧只在内存里算挥手方向，不保存、不上传、不显示预览。",
    )
    (!hasPermission && (permissionDenied || settings.airGestureEnabled))
        .takeIf { it }?.let {
        // 被拒，或开关开着但权限已被系统撤销/备份恢复带过来的无权限状态：
        // 相机不会启动，给出重新申请与系统设置两条路
        SettingsNote(
            listOf(
                "开关开着但还没有摄像头权限，相机不会启动；授权后立即生效。",
                "摄像头权限被拒绝，隔空挥手用不了，开关已保持关闭；其他功能不受影响。",
            )[permissionDenied.asBit()],
        )
        Row {
            TextButton(onClick = { requestCameraPermission() }) {
                Text("申请摄像头权限")
            }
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
    }
    (settings.airGestureEnabled && hasPermission).takeIf { it }?.let {
        SettingsInfoRow(
            "相机状态",
            listOf("启动中…", "运行中（低分辨率帧差判定）")[airState.running.asBit()],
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
                "这是帧差算法的真实边界，不会假装识别。离开本页" +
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
    tempoState.running.takeIf { it }?.let {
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
                .clip(YieYuShapes.pill)
                .background(tokens.glassTint.copy(alpha = 0.35f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(tempoState.progress.coerceIn(0f, 1f))
                    .height(8.dp)
                    .clip(YieYuShapes.pill)
                    .background(tokens.accent),
            )
        }
        SettingsInfoRow(
            "训练进度",
            buildString {
                plan?.let { plan ->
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
    }
    tempoState.running.takeUnless { it }?.let {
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
        (fromDraft == toDraft).takeIf { it }?.let {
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
