package com.yieyu.feature.player.sections

import androidx.compose.foundation.clickable
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.SpectrumStyle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.SpectrumView

@Composable
internal fun SpectrumLeaf(
    spectrumFlow: StateFlow<FloatArray>,
    style: SpectrumStyle = SpectrumStyle.BARS,
    barHeight: Dp? = null,
    beatPulseFlow: StateFlow<Float> =
        kotlinx.coroutines.flow.MutableStateFlow(0f),
    beatPulseEnabled: Boolean = true,
    /** 点频谱进全屏流体可视化；null 不可点 */
    onTap: (() -> Unit)? = null,
) {
    val spectrum by spectrumFlow.collectAsStateWithLifecycle()
    // 节拍脉冲只在这个叶子收集（与频谱同 20fps），整页不跟着重组；
    // 开关关时传 0，画面与无脉冲时一致
    val beatPulse by beatPulseFlow.collectAsStateWithLifecycle()
    // 环形需要纵向空间才成环，其余样式保持原 48dp 不挤版式
    SpectrumView(
        bins = spectrum,
        style = style,
        modifier = onTap?.let { tap -> Modifier.clickable { tap() } }
            ?: Modifier,
        barHeight = barHeight
            ?: listOf(48.dp, 104.dp)
                [(style == SpectrumStyle.RING).compareTo(false)],
        beatPulse = beatPulse * beatPulseEnabled.compareTo(false),
    )
}

