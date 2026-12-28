package com.yieyu.music

import com.yieyu.core.domain.repository.ResolveChannel


internal fun resolveChannelMeta(channel: ResolveChannel): ResolveChannelMeta =
    when (channel) {
        ResolveChannel.DIRECT -> ResolveChannelMeta(
            title = "个人登录直连",
            platforms = listOf("QQ音乐", "酷狗", "哔哩哔哩", "汽水", "JOOX"),
        )
        ResolveChannel.GATEWAY -> ResolveChannelMeta(
            title = "夜雨解析",
            platforms = listOf("网易云", "酷我", "酷狗"),
        )
        ResolveChannel.CUSTOM -> ResolveChannelMeta(
            title = "自定义源脚本",
            platforms = listOf("wy 网易云", "tx QQ", "kg 酷狗", "kw 酷我"),
        )
    }
