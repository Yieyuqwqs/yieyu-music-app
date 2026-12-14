package com.yieyu.feature.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch

/** 空气感小板块（更多 > 音效）：激励器+谱折叠补高频亮度，默认关。
 * 强度滑杆常显，关时灰掉不消失，免得用户找不到调过的值。 */
@Composable
internal fun AirSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall

    fun emit(
        enabled: Boolean = state.airEnabled,
        amount: Float = state.airAmount,
    ) {
        onIntent(PlayerIntent.AirChanged(enabled = enabled, amount = amount))
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "空气感", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.airEnabled,
                onCheckedChange = { emit(enabled = it) },
            )
        }
        Text(
            text = "强度 " + (state.airAmount * 100).toInt() + "%",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
        CapsuleSlider(
            value = state.airAmount,
            onValueChange = { emit(amount = it) },
            enabled = state.airEnabled,
            valueRange = 0f..1f,
        )
        Text(
            text = "给被压缩砍掉的高频补一点亮度：侧链高通取高频，饱和与" +
                "谱折叠生成谐波再少量混回，高频本身已经很响时自动退让防刺耳。" +
                "这是听感修饰，不是无损还原，丢掉的信息造不回来；" +
                "低码率、发闷的录音更明显，本来就亮的歌建议关掉。",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
