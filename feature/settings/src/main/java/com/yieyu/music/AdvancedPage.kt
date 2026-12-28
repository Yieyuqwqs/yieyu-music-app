package com.yieyu.music

import androidx.compose.runtime.Composable


@Composable
internal fun AdvancedPage(
    state: SettingsUiState,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingRows(
        listOf(
            SettingRow.Title(id = "advanced.network.title", text = "网络"),
            SettingRow.Info(
                id = "advanced.network.info",
                label = "当前网络",
                value = "非计费网络（WiFi 等）",
                altValue = "计费网络",
                useAlt = state.meteredNetwork,
            ),
            SettingRow.Note(
                id = "advanced.network.note",
                text = "省流量封顶在播放设置；明文 http 放行在第三方解析服务（ALLOW_HTTP）。",
            ),
            SettingRow.Actions(
                id = "advanced.nav.actions",
                actions = listOf(
                    SettingAction(
                        label = "播放设置",
                        onClick = { onNavigate(SettingsPage.PLAYBACK) },
                    ),
                    SettingAction(
                        label = "解析服务",
                        onClick = { onNavigate(SettingsPage.RESOLVER) },
                    ),
                ),
            ),
            SettingRow.Title(id = "advanced.picker.title", text = "文件选择器"),
            SettingRow.Note(
                id = "advanced.picker.note",
                text = "背景图、下载目录、备份文件都走系统文件/相册选择器授权，" +
                    "不需要存储权限；相册选图不可用的机型会自动降级为文件选图。",
            ),
        ),
    )
}
