package com.yieyu.music

import android.Manifest
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.MusicAlarmMath
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class MusicAlarmViewModel @Inject constructor(
    private val player: MusicPlayer,
) : ViewModel() {
    val playbackState = player.state
}

/**
 * 音乐闹钟设置（播放设置 → 音乐闹钟小节）。
 * 权限状态如实展示：通知、全屏通知（Android 14+）；调度走系统闹钟
 * 通道，不需要精确闹钟权限——这点也写明，免得用户去系统设置里找。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicAlarmSettingsSection(viewModel: MusicAlarmViewModel = hiltViewModel()) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        MusicAlarmStore.init(context)
        // 进设置页顺手校准排程（改过系统时间/被杀后 nextTrigger 可能过期）
        if (MusicAlarmStore.settings.value.enabled) {
            MusicAlarmScheduler.reschedule(context)
        }
    }
    val settings by MusicAlarmStore.settings.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()

    var refreshTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    val notificationGranted = remember(refreshTick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
    }
    val fullScreenGranted = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= 34) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.canUseFullScreenIntent() ?: false
        } else {
            true
        }
    }

    fun apply(transform: (MusicAlarmSettings) -> MusicAlarmSettings) {
        MusicAlarmStore.update(context, transform)
        MusicAlarmScheduler.reschedule(context)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsNote(
            "到时从当前曲开头播放队列，音量在渐强时长内由小到大。" +
                "走系统闹钟通道：不需要精确闹钟权限，息屏也准时，" +
                "状态栏会显示闹钟图标。队列为空时不会响（会通知说明）。",
        )
        SettingsInfoRow(
            "将播放",
            playback.currentSong?.let { "${it.title} · ${it.artist} 起的队列" }
                ?: "队列为空——先选好一首歌/队列再开启",
        )
        SettingsToggleRow(
            title = "开启音乐闹钟",
            hint = if (settings.enabled && settings.nextTriggerAtMs > 0L) {
                "下次触发：" + SimpleDateFormat(
                    "M月d日 HH:mm",
                    Locale.getDefault(),
                ).format(Date(settings.nextTriggerAtMs)) +
                    "（${MusicAlarmMath.repeatLabel(settings.repeatMask)}）"
            } else {
                "开启后按下面时间排程"
            },
            checked = settings.enabled,
            onChange = { on -> apply { it.copy(enabled = on) } },
        )

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "%02d:%02d".format(settings.hour, settings.minute),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                TimePickerDialog(
                    context,
                    { _, hour, minute ->
                        apply { it.copy(hour = hour, minute = minute) }
                    },
                    settings.hour,
                    settings.minute,
                    true,
                ).show()
            }) { Text("选择时间") }
        }

        Text("重复", style = MaterialTheme.typography.bodyMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { index, label ->
                val selected = settings.repeatMask and (1 shl index) != 0
                CapsuleChip(
                    selected = selected,
                    onClick = {
                        apply {
                            it.copy(
                                repeatMask = if (selected) {
                                    it.repeatMask and (1 shl index).inv()
                                } else {
                                    it.repeatMask or (1 shl index)
                                },
                            )
                        }
                    },
                ) { Text("周$label") }
            }
        }
        SettingsNote(
            "当前：" + MusicAlarmMath.repeatLabel(settings.repeatMask) +
                if (settings.repeatMask == 0) "（响完自动关闭）" else "",
        )

        Text(
            "音量渐强时长：${settings.fadeSeconds} 秒" +
                if (settings.fadeSeconds == 0) "（不渐强，直接满音量）" else "",
            style = MaterialTheme.typography.bodyMedium,
        )
        CapsuleSlider(
            value = settings.fadeSeconds.toFloat(),
            onValueChange = { value ->
                // 拖动中只改本地显示值，松手才落盘+重排程
                MusicAlarmStore.update(context) {
                    it.copy(fadeSeconds = value.toInt())
                }
            },
            onValueChangeFinished = { MusicAlarmScheduler.reschedule(context) },
            valueRange = 0f..300f,
        )

        SettingsInfoRow(
            "通知权限",
            if (notificationGranted) {
                "已允许（闹钟全屏提醒靠它）"
            } else {
                "未允许——闹钟响时可能没有全屏提醒，音乐仍会尝试播放"
            },
        )
        if (!notificationGranted &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            TextButton(
                onClick = {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
            ) { Text("请求通知权限") }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            SettingsInfoRow(
                "全屏通知权限",
                if (fullScreenGranted) {
                    "已允许（锁屏上能弹出闹钟页）"
                } else {
                    "未允许——锁屏上只会显示普通通知，音乐仍会播放"
                },
            )
            if (!fullScreenGranted) {
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    android.net.Uri.parse(
                                        "package:${context.packageName}",
                                    ),
                                ),
                            )
                        }
                    },
                ) { Text("去系统设置允许全屏通知") }
            }
        }
    }
}
