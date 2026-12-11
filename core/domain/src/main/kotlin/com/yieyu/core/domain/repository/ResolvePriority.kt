package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：播放取直链时按用户排的顺序逐个尝试，任一成功即用，
 * 全部失败才报错（错误信息汇总各通道原因）。
 *
 * - [DIRECT]：客户端直连平台官方接口解析（平台直连模块实现
 *   [ChannelPlayUrlProvider] 并以 Hilt @IntoSet 注册后自动入链；
 *   未注册时该通道在链上跳过，不假装能解析）
 * - [GATEWAY]：第三方解析服务（BASE_URL 网关，现行默认通道）
 * - [CUSTOM]：JS 自定义音源脚本（自定义源模块同上注册；未就绪时跳过）
 */
enum class ResolveChannel(val label: String) {
    DIRECT("平台直连"),
    GATEWAY("解析网关"),
    CUSTOM("自定义音源"),
    ;

    companion object {
        fun fromName(name: String?): ResolveChannel? =
            entries.firstOrNull { it.name == name }

        /** 持久化字符串（逗号分隔枚举名）→ 完整顺序：缺项按默认序补齐、重复去重 */
        fun parseOrder(raw: String?): List<ResolveChannel> {
            val parsed = raw.orEmpty().split(',')
                .mapNotNull { fromName(it.trim()) }
                .distinct()
            return parsed + entries.filter { it !in parsed }
        }
    }
}

/**
 * 非网关通道的解析实现接口：直连/自定义源模块实现后以
 * Hilt multibinding（@IntoSet）注册，组装层按用户排序调用。
 * 返回 null = 本通道对这首歌无能为力（继续下一通道）；
 * 抛异常 = 本通道失败（记录原因后继续下一通道）。
 */
interface ChannelPlayUrlProvider {
    val channel: ResolveChannel
    suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl?
}

/** 本地歌曲 id 前缀：id = "local:" + SAF content Uri 字符串，解析层短路直达文件 */
const val LOCAL_SONG_ID_PREFIX = "local:"

fun Song.isLocalFile(): Boolean = id.startsWith(LOCAL_SONG_ID_PREFIX)

fun Song.localUriString(): String? =
    id.removePrefix(LOCAL_SONG_ID_PREFIX).takeIf { isLocalFile() && it.isNotBlank() }
