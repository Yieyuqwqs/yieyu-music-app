package com.yieyu.core.domain.model

/** MV 一档清晰度直链。 */
data class MvQualityOption(
    val label: String,
    val url: String,
)

/** MV 可播流：视频直链按清晰度降序；哔哩音视频分轨时 [audioUrl] 单独给，播放器合并。 */
data class MvStream(
    val title: String,
    val options: List<MvQualityOption>,
    val audioUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
)
