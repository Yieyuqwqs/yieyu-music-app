package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

@Composable
internal fun PlayerOverlayTable(specs: List<OverlaySpec>) {
    specs.filter { it.visible }.forEach { spec ->
        key(spec.id) { spec.content() }
    }
}

