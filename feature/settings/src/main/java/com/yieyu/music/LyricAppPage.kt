package com.yieyu.music

import androidx.compose.runtime.Composable


@Composable
internal fun LyricAppPage(onNavigate: (SettingsPage) -> Unit) {
    // 歌词显示大板块（内容与交互/字号与排版/当前行位置/歌词动效/歌词顺序与启用/时间偏移说明）自带小节标题，
    // 整段在 LyricAppearanceSettingsSection 内；校准与桌面歌词接在其下方
    SettingRows(
        listOf(
            SettingRow.Custom(id = "lyricapp.section.custom") {
                LyricAppearanceSettingsSection()
            },
            SettingRow.Title(id = "lyricapp.calibration.title", text = "歌词校准"),
            SettingRow.Custom(id = "lyricapp.calibration.custom") {
                LyricCalibrationSection()
            },
            SettingRow.Title(id = "lyricapp.desktop.title", text = "桌面歌词"),
            SettingRow.Action(
                id = "lyricapp.desktop.action",
                action = SettingAction(
                    label = "去桌面歌词设置",
                    onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) },
                ),
            ),
        ),
    )
}
