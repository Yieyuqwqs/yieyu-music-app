package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.yieyu.core.ui.SettingsToggleRow


/** 失败三步小节（入口骨架，视觉细节待预览确认后协调者再调）：大分区「账号与音源」→ 子页「第三方解析服务」→
 * 本小节。 */
@Composable
internal fun FailurePolicySection(state: SettingsUiState, viewModel: SettingsViewModel) {
    val policy = state.failurePolicy.normalized()
    policy.order.forEachIndexed { index, step ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                SettingsToggleRow(
                    title = "${index + 1}. ${step.label}",
                    hint = step.hint,
                    checked = step !in policy.disabled,
                    onChange = { enabled ->
                        viewModel.onFailurePolicy(policy.withEnabled(step, enabled))
                    },
                )
            }
            TextButton(
                onClick = { viewModel.onFailurePolicy(policy.moveUp(step)) },
                enabled = index > 0,
            ) { Text("上移") }
        }
    }
}
