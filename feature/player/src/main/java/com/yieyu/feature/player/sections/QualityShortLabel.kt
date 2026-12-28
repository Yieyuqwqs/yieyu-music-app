package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.yieyu.core.domain.model.AudioQuality
import kotlinx.coroutines.flow.collect

/** 音质小字：无损档统一写「无损」，其余写码率（对齐截图 HQ 下的「无损」） */
internal fun qualityShortLabel(quality: AudioQuality): String = when (quality) {
    AudioQuality.STANDARD -> "128k"
    AudioQuality.HIGH -> "320k"
    AudioQuality.FLAC, AudioQuality.FLAC_24BIT, AudioQuality.MASTER -> "无损"
}

