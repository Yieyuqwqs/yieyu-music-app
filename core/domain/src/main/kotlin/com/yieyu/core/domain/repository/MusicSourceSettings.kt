package com.yieyu.core.domain.repository

/** 国内主流音乐平台（内置） */
enum class MusicPlatform(val label: String, val available: Boolean) {
    NETEASE("网易云音乐", true),
    QQ("QQ音乐", false),
    KUGOU("酷狗音乐", false),
    KUWO("酷我音乐", false),
    MIGU("咪咕音乐", false),
}

/** 平台选择（运行时切换，不需要重新打包） */
interface MusicSourceSettings {
    fun platform(): MusicPlatform
    fun update(platform: MusicPlatform)
}
