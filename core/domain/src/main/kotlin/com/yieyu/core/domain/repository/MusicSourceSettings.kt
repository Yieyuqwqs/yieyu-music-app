package com.yieyu.core.domain.repository

/** 音乐来源 */
enum class MusicSource {
    /** 内置示例数据 */
    MOCK,

    /** NeteaseCloudMusicApi 兼容服务（自建或公开地址） */
    NETEASE,
}

/** 运行时切换音乐来源（不需要重新打包） */
interface MusicSourceSettings {
    fun source(): MusicSource
    fun baseUrl(): String
    fun update(source: MusicSource, baseUrl: String)
}
