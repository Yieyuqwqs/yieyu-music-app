package com.yieyu.core.domain.repository

/** 音乐平台（接口由自建 API 代理，客户端只传 source 参数） */
enum class MusicPlatform(
    val label: String,
    val apiValue: String,
    /** 客户端是否有可用的公开搜索接口（目前只有网易云；其余平台只能解析直链） */
    val searchable: Boolean = false,
) {
    NETEASE("网易云音乐", "netease", searchable = true),
    QQ("QQ音乐", "qq"),
    KUGOU("酷狗音乐", "kugou"),
    KUWO("酷我音乐", "kuwo"),
    JOOX("JOOX", "joox"),
    FANQIE("番茄听书", "fanqie"),
    QISHUI("汽水音乐", "qishui"),
    BILIBILI("哔哩哔哩", "bilibili"),
}

interface MusicSourceSettings {
    fun platform(): MusicPlatform
    fun update(platform: MusicPlatform)
}
