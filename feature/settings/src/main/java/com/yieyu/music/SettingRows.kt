package com.yieyu.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsInfoRow
import com.yieyu.core.ui.SettingsToggleRow
import com.yieyu.core.ui.SettingsUnavailableRow
import com.yieyu.core.ui.AppPrefs

/**
 * 设置子页行描述符表（批 C 表驱动）：同质行（标题/说明/信息/开关/分段/动作）
 * 先声明成清单再统一渲染，入口增删与顺序一目了然，id 序列由守卫测试钉住，
 * 防入口被误删（自定义源导入键丢失那次回归）。
 *
 * 口径：文案在建表处求值（tr()/双态文案对都在调用处解析，渲染器不碰 i18n
 * 与状态源）；visible 用 Boolean 不用谓词，判定表达式显式留在建表处可审；
 * bespoke 内容（文件选择器、密码字段、拖拽排序、整段子组件）走 Custom
 * 逃生口，不为凑表驱动压扁交互。表在组合内现建、不用 remember 缓存整表，
 * 回调直达 viewModel/AppPrefs 原回调，不捕获旧状态。
 */
sealed interface SettingRow {
    /** 稳定键：入口清单守卫 + Compose key() 身份（开关/分段状态不串行） */
    val id: String
    val visible: Boolean

    data class Title(
        override val id: String,
        val text: String,
        override val visible: Boolean = true,
    ) : SettingRow

    /** bodyMedium 小标签（如「播放音质」）；colored=false 时不指定颜色，走内容色 */
    data class Label(
        override val id: String,
        val text: String,
        val colored: Boolean = true,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 说明行；双态文案对收口：useAlt 时显示 altText（如远程覆盖/自定义优先） */
    data class Note(
        override val id: String,
        val text: String,
        val altText: String? = null,
        val useAlt: Boolean = false,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 信息行；双态值收口：useAlt 时显示 altValue（如已开启/未开启） */
    data class Info(
        override val id: String,
        val label: String,
        val value: String,
        val altValue: String? = null,
        val useAlt: Boolean = false,
        override val visible: Boolean = true,
    ) : SettingRow

    data class Toggle(
        override val id: String,
        val title: String,
        val hint: String,
        val checked: Boolean,
        val onChange: (Boolean) -> Unit,
        override val visible: Boolean = true,
    ) : SettingRow

    data class Segmented(
        override val id: String,
        val options: List<String>,
        val selectedIndex: Int,
        val onSelect: (Int) -> Unit,
        val enabled: Boolean = true,
        override val visible: Boolean = true,
    ) : SettingRow

    data class Unavailable(
        override val id: String,
        val title: String,
        val reason: String,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 就近反馈消息（锚点对应子页才显示，语义同 SettingsInlineMessage） */
    data class Message(
        override val id: String,
        val state: SettingsUiState,
        val anchor: SettingsMessageAnchor,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 进行中行：转圈 + 文案（如扫描中/备份处理中），尺寸按原样传 */
    data class Busy(
        override val id: String,
        val text: String,
        override val visible: Boolean,
        val spinnerSize: Dp = 18.dp,
        val strokeWidth: Dp = 4.dp,
        val spacerWidth: Dp = 8.dp,
        val colored: Boolean = true,
    ) : SettingRow

    /** 单个动作按钮（TextButton/Button/OutlinedButton，形态见 SettingAction） */
    data class Action(
        override val id: String,
        val action: SettingAction,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 横排动作簇（原 Row spacedBy 8dp 的按钮组，含条件显隐的成员） */
    data class Actions(
        override val id: String,
        val actions: List<SettingAction>,
        val centered: Boolean = false,
        override val visible: Boolean = true,
    ) : SettingRow

    /** 逃生口：bespoke 内容原样渲染，只借 id/visible 进清单 */
    data class Custom(
        override val id: String,
        override val visible: Boolean = true,
        val content: @Composable () -> Unit,
    ) : SettingRow
}

enum class SettingActionStyle { TEXT, BUTTON, OUTLINED }

/**
 * 动作按钮描述：双态文案（选择/更换目录）、busy 转圈文案（测试中/清理中）、
 * 条件显隐都在字段里，渲染器统一出按钮，形态与原手写按钮逐项对齐。
 */
data class SettingAction(
    val label: String,
    val onClick: () -> Unit,
    val altLabel: String? = null,
    val useAlt: Boolean = false,
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val busy: Boolean = false,
    val busyLabel: String? = null,
    val style: SettingActionStyle = SettingActionStyle.TEXT,
    val tertiary: Boolean = false,
    val fullWidth: Boolean = false,
)

@Composable
fun SettingRows(rows: List<SettingRow>) {
    // 三层分页：子页内按小节标题分组，先列小选择，点进去只看本小节，
    // 不再一页堆全部；只有一个小节时直接展开不绕路。
    val groups = mutableListOf<Pair<SettingRow.Title, MutableList<SettingRow>>>()
    rows.forEach { row ->
        when (row) {
            is SettingRow.Title -> groups += row to mutableListOf(row)
            else -> groups.lastOrNull()?.second?.add(row)
                ?: run {
                    groups += SettingRow.Title(
                        id = row.id + ".overview",
                        text = "概览",
                    ) to mutableListOf(row)
                }
        }
    }
    var selectedId by rememberSaveable(rows.firstOrNull()?.id) {
        mutableStateOf<String?>(null)
    }
    val selected = groups.firstOrNull { it.first.id == selectedId }
    BackHandler(enabled = selected != null && groups.size > 1) {
        selectedId = null
    }
    val visibleRows = when {
        groups.size <= 1 -> rows
        selected != null -> selected.second
        else -> emptyList()
    }
    (groups.size > 1 && selected == null).takeIf { it }?.let { _ ->
        groups.forEach { (title, _) ->
            key(title.id + ".entry") {
                title.visible.takeIf { it }?.let { _ ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedId = title.id }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = title.text,
                            style = MaterialTheme.typography.titleMedium,
                            color = LocalYieYuTokens.current.onBackground,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleLarge,
                            color = LocalYieYuTokens.current.onBackgroundVariant,
                        )
                    }
                }
            }
        }
    }
    (groups.size > 1 && selected != null).takeIf { it }?.let { _ ->
        TextButton(onClick = { selectedId = null }) {
            Text("‹ 返回")
        }
    }
    visibleRows.forEach { row ->
        key(row.id) {
            row.visible.takeIf { it }?.let { _ ->
                when (row) {
                    is SettingRow.Title -> SettingsSectionTitle(row.text)
                    is SettingRow.Label -> Text(
                        text = row.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            row.colored -> LocalYieYuTokens.current.onBackground
                            else -> Color.Unspecified
                        },
                    )
                    is SettingRow.Note -> SettingsNote(
                        when {
                            row.useAlt -> row.altText ?: row.text
                            else -> row.text
                        },
                    )
                    is SettingRow.Info -> SettingsInfoRow(
                        row.label,
                        when {
                            row.useAlt -> row.altValue ?: row.value
                            else -> row.value
                        },
                    )
                    is SettingRow.Toggle -> SettingsToggleRow(
                        title = row.title,
                        hint = row.hint,
                        checked = row.checked,
                        onChange = row.onChange,
                    )
                    is SettingRow.Segmented -> CapsuleSegmented(
                        options = row.options,
                        selectedIndex = row.selectedIndex,
                        onSelect = row.onSelect,
                        enabled = row.enabled,
                    )
                    is SettingRow.Unavailable -> SettingsUnavailableRow(
                        title = row.title,
                        reason = row.reason,
                    )
                    is SettingRow.Message -> SettingsInlineMessage(row.state, row.anchor)
                    is SettingRow.Busy -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(row.spinnerSize),
                            strokeWidth = row.strokeWidth,
                        )
                        Spacer(Modifier.width(row.spacerWidth))
                        Text(
                            row.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                row.colored -> LocalYieYuTokens.current.onBackground
                                else -> Color.Unspecified
                            },
                        )
                    }
                    is SettingRow.Action -> SettingActionButton(row.action)
                    is SettingRow.Actions -> Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = when {
                            row.centered -> Alignment.CenterVertically
                            else -> Alignment.Top
                        },
                    ) {
                        row.actions.forEachIndexed { index, action ->
                            key(index) {
                                action.visible.takeIf { it }?.let { _ -> SettingActionButton(action) }
                            }
                        }
                    }
                    is SettingRow.Custom -> row.content()
                }
            }
        }
    }
}

@Composable
private fun SettingActionButton(action: SettingAction) {
    val modifier = when {
        action.fullWidth -> Modifier.fillMaxWidth()
        else -> Modifier
    }
    when (action.style) {
        SettingActionStyle.TEXT -> TextButton(
            onClick = action.onClick,
            enabled = action.enabled,
            modifier = modifier,
        ) { SettingActionLabel(action) }
        SettingActionStyle.BUTTON -> Button(
            onClick = action.onClick,
            enabled = action.enabled,
            colors = when {
                action.tertiary -> ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                )
                else -> ButtonDefaults.buttonColors()
            },
            modifier = modifier,
        ) { SettingActionLabel(action) }
        SettingActionStyle.OUTLINED -> OutlinedButton(
            onClick = action.onClick,
            enabled = action.enabled,
            modifier = modifier,
        ) { SettingActionLabel(action) }
    }
}

/** busy 时转圈 + busy 文案（14dp/2dp/6dp 与原手写一致），否则双态文案 */
@Composable
private fun SettingActionLabel(action: SettingAction) {
    when {
        action.busy -> {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text(action.busyLabel ?: action.label)
        }
        action.useAlt -> Text(action.altLabel ?: action.label)
        else -> Text(action.label)
    }
}
