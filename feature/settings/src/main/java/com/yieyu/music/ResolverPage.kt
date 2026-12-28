package com.yieyu.music

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.yieyu.core.ui.LocalYieYuTokens
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun ResolverPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            // 总开关：关后内置网关与自定义源脚本不参与解析，个人账号直连不受影响
            SettingRow.Toggle(
                id = "resolver.total.toggle",
                title = "启用第三方解析",
                hint = listOf(
                    "正在使用你填的自定义网关，内置夜雨解析不会覆盖它",
                    "夜雨解析 · 内置服务已启用，打开就能用，不用填地址和密钥",
                )[state.builtInGateway.compareTo(false)],
                checked = appPrefs.thirdPartyResolveEnabled,
                onChange = { value ->
                    AppPrefs.update { it.copy(thirdPartyResolveEnabled = value) }
                },
            ),
            SettingRow.Title(id = "resolver.priority.title", text = "解析优先级"),
            SettingRow.Custom(id = "resolver.priority.custom") {
                ResolvePrioritySection(
                    gatewayContent = { GatewaySettingsSection(state, viewModel) },
                )
            },
            SettingRow.Title(id = "resolver.customsource.title", text = "自定义源脚本"),
            SettingRow.Custom(id = "resolver.customsource.custom") {
                CustomSourceSectionGuard()
            },
            SettingRow.Title(id = "resolver.failure.title", text = "播放失败时怎么办"),
            SettingRow.Custom(id = "resolver.failure.custom") {
                FailurePolicySection(state, viewModel)
            },
            SettingRow.Title(id = "resolver.hotupdate.title", text = "热更新（远程配置）"),
            SettingRow.Info(
                id = "resolver.remoteversion.info",
                label = "配置版本",
                value = "v${state.remoteVersion}",
            ),
            SettingRow.Info(
                id = "resolver.remotechecked.info",
                label = "上次检查",
                value = state.remoteChecked,
            ),
            SettingRow.Note(id = "resolver.remoteurl.note.hot", text = state.remoteUrl),
            SettingRow.Action(
                id = "resolver.refresh.action",
                action = SettingAction(
                    label = "检查更新",
                    onClick = viewModel::refreshRemoteConfig,
                    enabled = !state.refreshingRemote,
                    busy = state.refreshingRemote,
                    busyLabel = "检查中…",
                    style = SettingActionStyle.BUTTON,
                ),
            ),
            SettingRow.Message(
                id = "resolver.remote.message",
                state = state,
                anchor = SettingsMessageAnchor.REMOTE,
            ),
            SettingRow.Custom(id = "resolver.remotenote.custom") {
                state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.accent,
                    )
                }
            },
        ),
    )
}
