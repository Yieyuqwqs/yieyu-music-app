package com.yieyu.music

import androidx.compose.runtime.Composable


@Composable
internal fun AccountsPage(state: SettingsUiState) {
    SettingRows(
        listOf(
            SettingRow.Title(id = "accounts.status.title", text = "当前状态"),
            SettingRow.Info(
                id = "accounts.platform.info",
                label = "当前音源平台",
                value = state.platform,
            ),
            SettingRow.Note(
                id = "accounts.anonymous.note",
                text = "默认匿名模式：搜索与播放不登录平台账号。" +
                    "登录解锁 QQ 全量搜索与网易云个人歌单。",
            ),
            SettingRow.Note(
                id = "accounts.platform.note",
                text = "当前平台「${state.platform}」：${state.platformNote}",
            ),
            SettingRow.Title(id = "accounts.login.title", text = "平台登录与凭据管理"),
            SettingRow.Custom(id = "accounts.login.custom") { PlatformAccountsSection() },
        ),
    )
}
