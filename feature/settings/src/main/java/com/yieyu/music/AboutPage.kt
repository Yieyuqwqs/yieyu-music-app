package com.yieyu.music

import androidx.compose.runtime.Composable


@Composable
internal fun AboutPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    // 结构与弹层在 AboutSettingsPage.kt（MPDL 结构），此处只挂载
    AboutSettingsPage(state, onNavigate)
}
