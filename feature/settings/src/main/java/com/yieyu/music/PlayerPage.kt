package com.yieyu.music

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun PlayerPage() {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            SettingRow.Title(id = "player.cover.title", text = "封面与频谱"),
            SettingRow.Custom(id = "player.cover.custom") {
                AppearanceSettingsSection(part = AppearancePart.PLAYER)
            },
            SettingRow.Title(id = "player.info.title", text = "歌曲信息、进度与迷你播放器"),
            SettingRow.Toggle(
                id = "player.miniplayer.toggle",
                title = "迷你播放器",
                hint = "有播放队列时悬浮在底栏上方，点按进播放页（与界面设置里同一开关）",
                checked = appPrefs.miniPlayerEnabled,
                onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
            ),
            SettingRow.Custom(id = "player.minilyric.custom") { MiniPlayerLyricToggleRow() },
        ),
    )
}
