package com.yieyu.core.domain.repository

/**
 * 音乐平台。
 *
 * 三个能力标记共用一条原则：**UI 上不许假装能做**。
 * 某个平台搜索没接就灰掉并说明；取链要卡密就先提示要卡密，而不是等用户点了播放再报错。
 */
enum class MusicPlatform(
    val label: String,
    val apiValue: String,
    /** 客户端是否有可用的公开搜索接口（目前只有网易云；其余平台只能解析直链） */
    val searchable: Boolean = false,
    /**
     * 解析服务对这个平台**是否要求卡密**（`authst` 字段）。
     *
     * 实测（2026-11-29，curl 直连 c.wwwweb.top/app/getUrl）：
     * - `wyy` 带空 authst 也能拿到真链 → false
     * - `qq` / `kugou` / `kuwo` 无有效卡密一律 `403 卡密验证失败: 卡密不存在` → true
     */
    val requiresAuthst: Boolean = false,
    /**
     * 解析服务要的 musicId 取自歌曲 id 的哪种形态。
     *
     * 这是最容易埋雷的一处：不同平台的"id"根本不是同一种东西。
     */
    val musicIdKind: MusicIdKind = MusicIdKind.PLAIN_ID,
) {
    NETEASE("网易云音乐", "netease", searchable = true, musicIdKind = MusicIdKind.PLAIN_ID),
    QQ("QQ音乐", "qq", requiresAuthst = true, musicIdKind = MusicIdKind.QQ_SONGMID),
    KUGOU("酷狗音乐", "kugou", requiresAuthst = true, musicIdKind = MusicIdKind.KUGOU_HASH),
    KUWO("酷我音乐", "kuwo", requiresAuthst = true, musicIdKind = MusicIdKind.PLAIN_ID),
    JOOX("JOOX", "joox"),
    FANQIE("番茄听书", "fanqie"),
    QISHUI("汽水音乐", "qishui"),
    BILIBILI("哔哩哔哩", "bilibili"),
}

/** 解析服务要求的 id 形态 */
enum class MusicIdKind {
    /** 直接就是数字/字符串 id（网易云、酷我） */
    PLAIN_ID,

    /** QQ 音乐的 songmid：14 位大小写敏感的字母数字，**不能改写大小写** */
    QQ_SONGMID,

    /** 酷狗的音乐 hash：解析服务只认小写 */
    KUGOU_HASH,
}

/**
 * 把歌曲 id 归一成解析服务要的形态。
 *
 * - QQ：原样（songmid 大小写敏感，改成小写就取不到）
 * - 酷狗：转小写（酷狗 hash 是十六进制，服务端按小写比对）
 * - 其余：原样
 */
fun MusicPlatform.normalizeMusicId(rawId: String): String {
    val trimmed = rawId.trim()
    return when (musicIdKind) {
        MusicIdKind.PLAIN_ID, MusicIdKind.QQ_SONGMID -> trimmed
        MusicIdKind.KUGOU_HASH -> trimmed.lowercase()
    }
}

interface MusicSourceSettings {
    fun platform(): MusicPlatform
    fun update(platform: MusicPlatform)
}
