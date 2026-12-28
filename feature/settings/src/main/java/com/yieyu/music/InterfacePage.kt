package com.yieyu.music

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle


@Composable
internal fun InterfacePage(onNavigate: (SettingsPage) -> Unit, externalPages: SettingsExternalPages) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()

    SettingRows(
        listOf(
            SettingRow.Title(
                id = "interface.greeting.title",
                text = tr("首页问候", "Home greeting"),
            ),
            SettingRow.Custom(id = "interface.greeting.custom") {
                externalPages.greetingSection()
            },
            SettingRow.Title(id = "interface.font.title", text = tr("字体", "Font")),
            SettingRow.Custom(id = "interface.font.custom") { FontSettingsSection() },
            // 底栏三项只换载体：文案/默认值/行为逐字不变，底栏本体零触碰
            SettingRow.Title(
                id = "interface.bottombar.title",
                text = tr("底栏样式", "Bottom bar"),
            ),
            SettingRow.Segmented(
                id = "interface.bottombar.style",
                options = BottomBarStyle.entries.map { it.label },
                selectedIndex = appPrefs.bottomBarStyle.ordinal,
                onSelect = { index ->
                    AppPrefs.update { it.copy(bottomBarStyle = BottomBarStyle.entries[index]) }
                },
            ),
            SettingRow.Toggle(
                id = "interface.bottombar.labels",
                title = tr("底栏文字标签", "Bottom bar labels"),
                hint = tr("关掉只剩图标，底栏更矮", "Icons only when off"),
                checked = appPrefs.bottomBarLabels,
                onChange = { value -> AppPrefs.update { it.copy(bottomBarLabels = value) } },
            ),
            SettingRow.Toggle(
                id = "interface.miniplayer.toggle",
                title = tr("迷你播放器", "Mini player"),
                hint = "有播放队列时悬浮在底栏上方，点按进播放页；关掉后从通知栏进播放页",
                checked = appPrefs.miniPlayerEnabled,
                onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
            ),
            SettingRow.Title(
                id = "interface.back.title",
                text = tr("返回与手势", "Back & gestures"),
            ),
            SettingRow.Toggle(
                id = "interface.back.tolist",
                title = "设置子页返回先回列表",
                hint = "开：在设置子页按返回先回设置列表；关：直接退出设置页。" +
                    "系统返回手势/按键本身由系统决定，这里只管 App 内的返回层级",
                checked = appPrefs.settingsBackToList,
                onChange = { value -> AppPrefs.update { it.copy(settingsBackToList = value) } },
            ),
            SettingRow.Toggle(
                id = "interface.back.retap",
                title = "重按当前 Tab 回根页面",
                hint = "在二级页重按底部当前 Tab，弹回该 Tab 的根页面",
                checked = appPrefs.retapTabToRoot,
                onChange = { value -> AppPrefs.update { it.copy(retapTabToRoot = value) } },
            ),
            SettingRow.Note(
                id = "interface.back.note.swipe",
                text = "播放页横滑切歌已按你的要求移除（与左右浏览歌词冲突），" +
                    "不提供开关；迷你播放器横滑切歌、队列左滑删除保持原样。",
            ),
            SettingRow.Note(
                id = "interface.back.note.gesture",
                text = "摇一摇切歌、前置摄像头隔空挥手切歌在单独一页，两个开关默认关；" +
                    "摄像头权限只在你打开隔空挥手开关时才申请。",
            ),
            SettingRow.Action(
                id = "interface.gesture.action",
                action = SettingAction(
                    label = "去摇一摇与手势切歌",
                    onClick = { onNavigate(SettingsPage.GESTURE_SKIP) },
                ),
            ),
            SettingRow.Title(
                id = "interface.appearance.title",
                text = tr("外观", "Appearance"),
            ),
            SettingRow.Action(
                id = "interface.theme.action",
                action = SettingAction(
                    label = "去主题与背景调节",
                    onClick = { onNavigate(SettingsPage.THEME) },
                ),
            ),
        ),
    )
}

// ---------------------------------------------------------------- 播放与歌词
