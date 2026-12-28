package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 播放错误人话表：标记组 -> 给用户看的话，顺序即优先级（已跳过/音质/恢复这类场景话先于
 * 通用分类）。原文可能带直链、通道明细、异常类名，一律不回显——只认标记、只出表内文案；
 * 没命中任何标记也只给一句兜底人话，绝不把原文透传到界面。 */
internal val PLAYBACK_ERROR_HUMAN_TABLE: List<Pair<List<String>, String>> = listOf(
    listOf("已跳过") to "这首没播成，已跳到下一首",
    listOf("音质切换") to "音质切换没成功",
    listOf("恢复播放") to "上次的播放没恢复上",
    listOf("加密") to "拿到的是加密音频，这首暂时播不出，换低一档音质再试",
    listOf("试听") to "这首只有试听片段，完整版暂时拿不到",
    listOf("vip", "付费", "会员") to "这首需要会员才能播",
    listOf("版权", "下架", "地区", "copyright", "region") to
        "这首受版权或地区限制，暂时播不了",
    listOf(
        "过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
        "429", "too many requests", "rate limit",
    ) to "请求太频繁了，稍等一会儿再试",
    listOf(
        "403", "401", "卡密", "鉴权", "未授权", "不支持匿名",
        "unauthorized", "forbidden",
    ) to "解析服务没通过验证，检查设置里的解析配置",
    listOf(
        "timeout", "timed out", "超时", "unknownhost",
        "unable to resolve host", "网络", "连接失败", "connection",
        "ssl", "握手", "socket", "unreachable", "断网",
    ) to "网络不太顺畅，检查网络后重试",
    listOf(
        "decoding", "decoder", "解码", "unsupported", "格式不支持",
        "parsing", "extractor",
    ) to "这首的音频格式暂时播不了",
    listOf(
        "404", "not found", "不存在", "找不到", "取不到",
        "没有可用", "无可用", "占位音频", "没有直链", "无直链",
    ) to "没找到这首的播放地址",
)

