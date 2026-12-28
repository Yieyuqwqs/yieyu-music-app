package com.yieyu.music

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun GeneralPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    // 震动开关：app_prefs / haptics_enabled（默认 true），根布局按此门控 LocalHapticFeedback
    val prefs = remember(context) {
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
    }
    // 不用 rememberSaveable：保存的旧值会在备份恢复改了偏好后回放，
    // 开关显示与真实门控不一致。每次进页现读偏好才是真相
    var hapticsEnabled by remember(prefs) {
        mutableStateOf(prefs.getBoolean("haptics_enabled", true))
    }

    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            SettingRow.Title(id = "general.language.title", text = tr("语言", "Language")),
            SettingRow.Segmented(
                id = "general.language.segmented",
                options = AppLanguage.entries.map { it.label },
                selectedIndex = appPrefs.language.ordinal,
                onSelect = { index ->
                    AppPrefs.update { it.copy(language = AppLanguage.entries[index]) }
                },
            ),
            SettingRow.Note(
                id = "general.language.note",
                text = tr(
                    "切换即时生效，不用重启。已翻译：底栏、设置列表与主要子页、" +
                        "搜索与歌单主流程；未翻译处回退中文，不会空白。",
                    "Applies instantly, no restart needed. Translated: bottom bar, " +
                        "settings list and main subpages, search and library flows; " +
                        "untranslated text falls back to Chinese.",
                ),
            ),
            SettingRow.Title(id = "general.feedback.title", text = "反馈"),
            SettingRow.Toggle(
                id = "general.haptics.toggle",
                title = "震动反馈",
                hint = "点按、切换等操作时的触感反馈；关掉后全 App 不再震动",
                checked = hapticsEnabled,
                onChange = { value ->
                    hapticsEnabled = value
                    prefs.edit().putBoolean("haptics_enabled", value).apply()
                },
            ),
            SettingRow.Title(id = "general.list.title", text = "歌曲列表与搜索习惯"),
            SettingRow.Info(
                id = "general.platform.info",
                label = "当前音源平台",
                value = state.platform,
            ),
            SettingRow.Note(
                id = "general.platform.note",
                text = "当前平台「${state.platform}」：${state.platformNote}",
            ),
            SettingRow.Note(
                id = "general.search.note",
                text = "搜索平台在搜索页切换；搜索历史随「缓存设置 → 清理缓存」一并清除。",
            ),
            SettingRow.Action(
                id = "general.cache.action",
                action = SettingAction(
                    label = "去缓存设置",
                    onClick = { onNavigate(SettingsPage.CACHE) },
                ),
            ),
        ),
    )
}
