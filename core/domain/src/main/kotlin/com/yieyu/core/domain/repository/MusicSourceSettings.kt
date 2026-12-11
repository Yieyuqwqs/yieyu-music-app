package com.yieyu.core.domain.repository

/** 客户端搜索接入程度。UI 文案必须与它对齐，不许假装能搜。 */
enum class PlatformSearchLevel {
    /** 完整搜索：歌名/歌手/专辑/时长/封面齐全 */
    FULL,

    /** 降级搜索：只能拿到部分字段（如 QQ smartbox 无专辑/时长/封面） */
    DEGRADED,

    /** 没有可用的匿名公开搜索接口 */
    NONE,
}

/**
 * 音乐平台。
 *
 * 能力标记共用一条原则：**UI 上不许假装能做**。
 * 能搜的标搜索等级；能解析的标 [resolvable]；两者都没有的如实标「未接入」。
 * 本 App 没有授权/激活系统，文案里不要假设它存在。
 *
 * 接入程度以 2026-12-11 匿名实测为准（只探元数据与直链可达性）：
 * - 网易云 / 酷我：搜索与解析均实测可用
 * - 酷狗：搜索/联想/歌词/封面可用，但默认解析服务对 kugou 回 403 → 暂不可播
 * - QQ：正式搜索要求登录，只有 smartbox 降级搜索；解析同样回 403 → 暂不可播
 * - 汽水：单曲直搜为空，经「搜歌单 → 歌单详情」降级搜索；解析实测出链
 * - 哔哩：搜索元数据可用，解析服务无对应 platform 映射 → 可搜不可播
 * - JOOX / 番茄：匿名搜索被登录/人机验证拦住 → 未接入
 */
enum class MusicPlatform(
    val label: String,
    val apiValue: String,
    val searchLevel: PlatformSearchLevel = PlatformSearchLevel.NONE,
    /** 解析服务（IKUN / LX-Source）是否有这个平台的 platform code 映射 */
    val resolvable: Boolean = false,
    /** 解析映射存在，但默认解析服务实测拒绝（403）：能搜、暂不可播，文案要如实 */
    val resolveBlocked: Boolean = false,
    /**
     * 解析服务要的 musicId 取自歌曲 id 的哪种形态。
     *
     * 这是最容易埋雷的一处：不同平台的"id"根本不是同一种东西。
     */
    val musicIdKind: MusicIdKind = MusicIdKind.PLAIN_ID,
) {
    NETEASE(
        "网易云音乐", "netease",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true,
    ),
    QQ(
        "QQ音乐", "qq",
        searchLevel = PlatformSearchLevel.DEGRADED, resolvable = true, resolveBlocked = true,
        musicIdKind = MusicIdKind.QQ_SONGMID,
    ),
    KUGOU(
        "酷狗音乐", "kugou",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true, resolveBlocked = true,
        musicIdKind = MusicIdKind.KUGOU_HASH,
    ),
    KUWO(
        "酷我音乐", "kuwo",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true,
    ),
    JOOX("JOOX", "joox"),
    FANQIE("番茄听书", "fanqie"),
    QISHUI(
        "汽水音乐", "qishui",
        searchLevel = PlatformSearchLevel.DEGRADED, resolvable = true,
    ),
    BILIBILI(
        "哔哩哔哩", "bilibili",
        searchLevel = PlatformSearchLevel.FULL, resolvable = false,
    ),
    ;

    /** 客户端能不能搜（完整或降级都算能搜，降级要在 UI 明示字段不全） */
    val searchable: Boolean get() = searchLevel != PlatformSearchLevel.NONE

    /** 平台选择器里的能力说明，与真实能力对齐 */
    val capabilityNote: String
        get() = when {
            resolveBlocked && searchLevel == PlatformSearchLevel.DEGRADED ->
                "降级搜索（信息不全）· 暂不可播放"
            resolveBlocked -> SEARCHABLE_NOT_PLAYABLE
            searchLevel == PlatformSearchLevel.FULL && resolvable -> "可搜索 · 可播放"
            searchLevel == PlatformSearchLevel.DEGRADED && resolvable ->
                "降级搜索（经歌单）· 可播放"
            searchLevel != PlatformSearchLevel.NONE && !resolvable -> SEARCHABLE_NOT_PLAYABLE
            searchLevel == PlatformSearchLevel.NONE && resolvable -> "搜索未接入（仅解析）"
            else -> "未接入"
        }

    companion object {
        /** 能搜但播不了的能力文案（解析被拒 / 无解析映射两种情况共用一句） */
        const val SEARCHABLE_NOT_PLAYABLE = "可搜索 · 暂不可播放"
    }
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
