package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.MenuRow
import com.yieyu.feature.player.components.SwitchRow

@Composable
internal fun MoreRows(rows: List<MoreRowSpec>) {
    rows.filter { it.visible }.forEach { spec ->
        key(spec.id) {
            when (spec) {
                is MoreRowSpec.Menu -> MenuRow(
                    icon = when {
                        spec.useAlt -> spec.altIcon ?: spec.icon
                        else -> spec.icon
                    },
                    label = when {
                        spec.useAlt -> spec.altLabel ?: spec.label
                        else -> spec.label
                    },
                    onClick = spec.onClick,
                    sublabel = when {
                        spec.useAlt -> spec.altSublabel
                        else -> spec.sublabel
                    },
                    enabled = spec.enabled,
                    chevron = spec.chevron,
                )
                is MoreRowSpec.Switch -> SwitchRow(
                    label = spec.label,
                    checked = spec.checked,
                    onCheckedChange = spec.onCheckedChange,
                    sublabel = spec.sublabel,
                )
                is MoreRowSpec.Gap -> Spacer(Modifier.height(spec.height))
                is MoreRowSpec.Custom -> spec.content()
            }
        }
    }
}

