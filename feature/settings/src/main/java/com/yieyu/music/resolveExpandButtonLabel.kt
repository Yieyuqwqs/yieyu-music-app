package com.yieyu.music

import com.yieyu.core.domain.repository.ResolveChannel


/** 展开按钮名按通道说全：网关行展开的是自定义网关字段，不叫「脚本设置」 */
fun resolveExpandButtonLabel(channel: ResolveChannel, expanded: Boolean): String {
    val labels = when (channel) {
        ResolveChannel.GATEWAY -> listOf("自定义网关 · 展开", "自定义网关 · 收起")
        ResolveChannel.CUSTOM -> listOf("脚本设置 · 展开", "脚本设置 · 收起")
        ResolveChannel.DIRECT -> listOf("直连设置 · 展开", "直连设置 · 收起")
    }
    return labels[expanded.compareTo(false)]
}
