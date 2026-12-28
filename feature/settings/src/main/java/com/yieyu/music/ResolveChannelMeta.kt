package com.yieyu.music



/** 解析通道条目文案：标题/说明/平台标注与真实支持对齐，不编造 */
internal data class ResolveChannelMeta(
    val title: String,
    val platforms: List<String>,
)
