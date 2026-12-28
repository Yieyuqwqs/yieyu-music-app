package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 播放错误原文 -> 人话；无错误（null/空白）返回 null，界面据此不占错误行。 */
internal fun playbackErrorHumanText(raw: String?): String? =
    raw?.takeIf { it.isNotBlank() }?.let { text ->
        val lower = text.lowercase()
        PLAYBACK_ERROR_HUMAN_TABLE
            .firstOrNull { (markers, _) -> markers.any { it in lower } }
            ?.second ?: "这首没播成"
    }

