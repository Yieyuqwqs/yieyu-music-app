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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.util.MusicAlarmMath
import kotlinx.coroutines.flow.StateFlow
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.CapsuleSlider
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class MusicAlarmViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
) : ViewModel() {
    val playbackState = player.state
    val librarySnapshot: StateFlow<LibrarySnapshot> = library.snapshot

    /** 选歌池：收藏+歌单+最近并集（与双耳选歌同源） */
    fun pool(): List<Song> = SmartPlaylists.pool(library.snapshot.value)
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
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val songPool = remember(library) { viewModel.pool() }
    var pickingSong by rememberSaveable { mutableStateOf(false) }
    var pickingPlaylist by rememberSaveable { mutableStateOf(false) }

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
            "到时播放下面选定的来源，音量在渐强时长内由小到大。" +
                "走系统闹钟通道：不需要精确闹钟权限，息屏也准时，" +
                "状态栏会显示闹钟图标。指定歌曲/歌单失效时会通知并回退" +
                "当前队列；都没得播时不会响（会通知说明）。",
        )
        SettingsInfoRow(
            "将播放",
            when (settings.sourceKind) {
                MusicAlarmMath.AlarmSourceKind.QUEUE ->
                    playback.currentSong?.let {
                        "${it.title} · ${it.artist} 起的当前队列"
                    } ?: "当前队列为空——先选好一首歌/队列再开启"
                MusicAlarmMath.AlarmSourceKind.SONG ->
                    settings.sourceSong()?.let {
                        "指定单曲：${it.title} · ${it.artist}"
                    } ?: "指定单曲已失效——到时会回退当前队列并通知"
                MusicAlarmMath.AlarmSourceKind.PLAYLIST -> {
                    val playlist = library.playlists
                        .firstOrNull { it.id == settings.sourcePlaylistId }
                    when {
                        playlist == null ->
                            "歌单「${settings.sourcePlaylistName}」已被删除" +
                                "——到时会回退当前队列并通知"
                        playlist.songs.isEmpty() ->
                            "歌单「${playlist.name}」是空的" +
                                "——到时会回退当前队列并通知"
                        else -> "指定歌单：${playlist.name}" +
                            "（${playlist.songs.size} 首，从第一首播）"
                    }
                }
            },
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
            onChange = { on ->
                apply {
                    if (on) {
                        it.copy(enabled = true)
                    } else {
                        // 关闹钟连贪睡链一起关，不留一个还会响的贪睡
                        it.copy(
                            enabled = false,
                            snoozeTriggerAtMs = 0L,
                            snoozeCount = 0,
                        )
                    }
                }
                if (!on) MusicAlarmNotifications.cancelSnooze(context)
            },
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

        Text("闹钟选歌", style = MaterialTheme.typography.bodyMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CapsuleChip(
                selected = settings.sourceKind ==
                    MusicAlarmMath.AlarmSourceKind.QUEUE,
                onClick = {
                    apply {
                        it.copy(
                            sourceKind = MusicAlarmMath.AlarmSourceKind.QUEUE,
                        )
                    }
                },
            ) { Text("当前队列") }
            CapsuleChip(
                selected = settings.sourceKind ==
                    MusicAlarmMath.AlarmSourceKind.SONG,
                onClick = { pickingSong = true },
            ) {
                Text(
                    settings.sourceSong()?.let { "单曲：${it.title}" }
                        ?: "指定单曲…",
                )
            }
            CapsuleChip(
                selected = settings.sourceKind ==
                    MusicAlarmMath.AlarmSourceKind.PLAYLIST,
                onClick = { pickingPlaylist = true },
            ) {
                Text(
                    settings.sourcePlaylistName.takeIf { it.isNotBlank() }
                        ?.let { "歌单：$it" } ?: "指定歌单…",
                )
            }
        }
        SettingsNote(
            "指定单曲播完顺着当前队列续播，单曲失效自动切下一首并通知；" +
                "指定歌单到点取歌单最新曲目整队播放。",
        )

        Text("贪睡", style = MaterialTheme.typography.bodyMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MusicAlarmMath.SNOOZE_MINUTE_OPTIONS.forEach { minutes ->
                CapsuleChip(
                    selected = settings.snoozeMinutes == minutes,
                    onClick = { apply { it.copy(snoozeMinutes = minutes) } },
                ) { Text("$minutes 分钟") }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(0, 1, 3, 5).forEach { maxCount ->
                CapsuleChip(
                    selected = settings.snoozeMaxCount == maxCount,
                    onClick = { apply { it.copy(snoozeMaxCount = maxCount) } },
                ) {
                    Text(if (maxCount == 0) "不许贪睡" else "最多 $maxCount 次")
                }
            }
        }
        if (settings.snoozeTriggerAtMs > System.currentTimeMillis()) {
            SettingsInfoRow(
                "贪睡中",
                SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(Date(settings.snoozeTriggerAtMs)) +
                    " 再响（已贪睡 ${settings.snoozeCount} 次）",
            )
            TextButton(
                onClick = { MusicAlarmScheduler.cancelSnooze(context) },
            ) { Text("取消贪睡") }
        } else {
            SettingsNote(
                "闹钟响时全屏页与通知里可贪睡，暂停后按上面时长重排；" +
                    "达到次数上限后不再提供贪睡。",
            )
        }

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
    if (pickingSong) {
        AlarmSongPickerDialog(
            pool = songPool,
            onDismiss = { pickingSong = false },
            onPick = { song ->
                pickingSong = false
                apply { it.withSourceSong(song) }
            },
        )
    }
    if (pickingPlaylist) {
        AlarmPlaylistPickerDialog(
            playlists = library.playlists,
            onDismiss = { pickingPlaylist = false },
            onPick = { playlist ->
                pickingPlaylist = false
                apply {
                    it.copy(
                        sourceKind = MusicAlarmMath.AlarmSourceKind.PLAYLIST,
                        sourcePlaylistId = playlist.id,
                        sourcePlaylistName = playlist.name,
                    )
                }
            },
        )
    }
}

/** 闹钟指定单曲选择（资料库并集，可搜索；与双耳选歌同池同形态） */
@Composable
private fun AlarmSongPickerDialog(
    pool: List<Song>,
    onDismiss: () -> Unit,
    onPick: (Song) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(pool, query) {
        if (query.isBlank()) {
            pool
        } else {
            pool.filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.artist.contains(query, ignoreCase = true)
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("闹钟指定单曲") },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("搜歌名 / 歌手") },
                    shape = YieYuShapes.card,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (filtered.isEmpty()) {
                    Text(
                        if (pool.isEmpty()) {
                            "资料库里还没有歌，先收藏几首再来。"
                        } else {
                            "没找到，换个关键词试试。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else {
                    LazyColumn(Modifier.height(360.dp)) {
                        itemsIndexed(
                            filtered,
                            key = { index, song ->
                                "${song.source.name}:${song.id}#$index"
                            },
                        ) { _, song ->
                            SongLine(
                                song = song,
                                onClick = { onPick(song) },
                                modifier = Modifier.padding(vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 闹钟指定歌单选择（自建歌单；空歌单可选但会明示到点回退） */
@Composable
private fun AlarmPlaylistPickerDialog(
    playlists: List<UserPlaylist>,
    onDismiss: () -> Unit,
    onPick: (UserPlaylist) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("闹钟指定歌单") },
        text = {
            if (playlists.isEmpty()) {
                Text(
                    "还没有自建歌单，先去资料库建一个再来。",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                LazyColumn(Modifier.height(360.dp)) {
                    itemsIndexed(
                        playlists,
                        key = { _, playlist -> playlist.id },
                    ) { _, playlist ->
                        Row(
                            Modifier.fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    playlist.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    if (playlist.songs.isEmpty()) {
                                        "空歌单——到点会回退当前队列并通知"
                                    } else {
                                        "${playlist.songs.size} 首，从第一首播"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            TextButton(onClick = { onPick(playlist) }) {
                                Text("选它")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
