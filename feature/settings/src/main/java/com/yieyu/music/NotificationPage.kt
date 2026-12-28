package com.yieyu.music

import androidx.compose.runtime.Composable
import com.yieyu.core.domain.repository.CarLyricMode
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun NotificationPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val lockScreenLyricOn = appPrefs.islandLyricEnabled &&
        state.carLyricMode != CarLyricMode.OFF
    SettingRows(
        listOf(
            SettingRow.Title(id = "notification.bar.title", text = "通知栏"),
            SettingRow.Note(
                id = "notification.bar.note",
                text = "通知栏提供播放控制与当前歌曲信息，样式随系统媒体通知走，未接入自定义操作按钮配置。",
            ),
            SettingRow.Custom(id = "notification.health.custom") {
                NotificationHealthSection()
            },
            SettingRow.Title(id = "notification.bluetooth.title", text = "蓝牙 / 车载歌词推送"),
            SettingRow.Note(
                id = "notification.bluetooth.note",
                text = "把当前歌词行写进蓝牙/车机会话信息。车机和耳机没有歌词栏，只能借标题/副标题栏；" +
                    "到底显不显示、显示哪一栏取决于车机/耳机的协议与固件，" +
                    "本机只能保证写进去且不刷爆蓝牙。通知栏不受影响，仍显示歌名与歌手",
            ),
            SettingRow.Segmented(
                id = "notification.bluetooth.segmented",
                options = CarLyricMode.entries.map { it.label },
                selectedIndex = CarLyricMode.entries.indexOf(state.carLyricMode),
                onSelect = { viewModel.onCarLyricMode(CarLyricMode.entries[it]) },
            ),
            SettingRow.Title(id = "notification.system.title", text = "系统联动（歌词推送）"),
            SettingRow.Toggle(
                id = "notification.lyricon.toggle",
                title = "Lyricon（词幕）歌词推送",
                hint = "按官方 Provider 协议推送整首歌词（行/逐字/翻译）+ 进度。" +
                    "显示需要你装 Lyricon 并在 LSPosed 启用其模块（作用域：系统界面）；" +
                    "没装时推送无副作用。需要 Android 8.1+",
                checked = appPrefs.lyriconEnabled,
                onChange = { value -> AppPrefs.update { it.copy(lyriconEnabled = value) } },
            ),
            SettingRow.Toggle(
                id = "notification.island.toggle",
                title = "音乐上岛（流体云 / 锁屏歌词）",
                hint = "把整首 LRC 按 lyricInfo 协议写进媒体会话，供 ColorOS 等系统" +
                    "流体云/锁屏歌词读取。是否真的上岛取决于系统版本与白名单，" +
                    "本机只能保证按协议写进去",
                checked = appPrefs.islandLyricEnabled,
                onChange = { value -> AppPrefs.update { it.copy(islandLyricEnabled = value) } },
            ),
            SettingRow.Action(
                id = "notification.desktop.action",
                action = SettingAction(
                    label = "桌面悬浮歌词去「桌面歌词设置」",
                    onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) },
                ),
            ),
            SettingRow.Title(id = "notification.lockscreen.title", text = "锁屏歌词"),
            SettingRow.Info(
                id = "notification.island.info",
                label = "上岛通道（lyricInfo）",
                value = "未开启",
                altValue = "已开启",
                useAlt = appPrefs.islandLyricEnabled,
            ),
            SettingRow.Info(
                id = "notification.subtitle.info",
                label = "副标题借栏（当前行）",
                value = when (state.carLyricMode) {
                    CarLyricMode.OFF -> "未开启"
                    CarLyricMode.TITLE -> "歌词作标题（锁屏标题显示歌词行）"
                    CarLyricMode.SUBTITLE -> "歌词作副标题（锁屏副标题显示歌词行）"
                },
            ),
            SettingRow.Toggle(
                id = "notification.lockscreen.toggle",
                title = "开启锁屏歌词（两条通道一起开）",
                hint = "同时打开上岛推送 + 副标题借栏；关掉则两条一起关。" +
                    "单独调某一条用上面的开关/选项。锁屏播控本身的状态见上方「锁屏 / 状态栏播控状态」",
                checked = lockScreenLyricOn,
                onChange = { on ->
                    AppPrefs.update { it.copy(islandLyricEnabled = on) }
                    viewModel.onCarLyricMode(
                        CarLyricMode.SUBTITLE.takeIf { on } ?: CarLyricMode.OFF,
                    )
                },
            ),
        ),
    )
}
