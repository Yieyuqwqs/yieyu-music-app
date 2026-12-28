package com.yieyu.music

import androidx.compose.runtime.Composable


@Composable
internal fun ThemePage() {
    SettingRows(
        listOf(
            SettingRow.Title(id = "theme.appearance.title", text = "背景图与自定义颜色"),
            SettingRow.Custom(id = "theme.appearance.custom") {
                AppearanceSettingsSection(part = AppearancePart.THEME)
            },
            SettingRow.Title(id = "theme.mode.title", text = "主题模式"),
        ),
    )
}
