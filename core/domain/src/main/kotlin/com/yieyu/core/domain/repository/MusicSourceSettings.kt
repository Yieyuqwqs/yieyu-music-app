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
 * - 酷狗：默认解析服务回 403，但 m.kugou.com playInfo 匿名直连可播免费曲目
 *   （Range 206 实测）；付费曲目回「需要付费」，需 VIP 登录直连
 * - QQ：正式搜索要求登录，只有 smartbox 降级搜索；musicu vkey 匿名回
 *   retcode=104009（invalidq），登录（musickey）后可直连播放免费曲目
 * - 汽水：search/all 单曲直搜实测可用；h5 track_v2 直连出明文 m4a，
 *   但版权曲目匿名只有 30–60 秒试听（时长校验拦截，不拿试听冒充全曲），
 *   登录后直连完整版；解析网关给的直链是 CENC 加密（enca/senc 盒实测），不可播
 * - 哔哩：pagelist + playurl dash 音频流匿名直连可播（需 Referer 头）
 * - JOOX：web_search/web_get_songinfo 已真接入（登录 cookie 只发
 *   joox.com、country 取账号 reg_country），但服务端按 IP 判地区版权：
 *   大陆出口实测 code=-2 恒空、登录也绕不过，明确报地区受限；
 *   服务区网络+服务区账号才可搜可播（封面字段不保证，故降级搜索）
 * - 番茄：没有 Web 面、只有 App，搜索 API 空响应 + 设备风控滑块验证，
 *   无匿名路径 → 未接入
 */
enum class MusicPlatform(
    val label: String,
    val apiValue: String,
    val searchLevel: PlatformSearchLevel = PlatformSearchLevel.NONE,
    /** 解析服务（IKUN / LX-Source）是否有这个平台的 platform code 映射 */
    val resolvable: Boolean = false,
    /** 解析映射存在，但默认解析服务实测拒绝（403），文案要如实 */
    val resolveBlocked: Boolean = false,
    /** 客户端直连官方接口可取播放直链（DIRECT 解析通道，见 DirectPlayResolver） */
    val directPlay: Boolean = false,
    /** JS 自定义音源有这个平台的落雪码（wy/tx/kg/kw，见 LxProtocol.codeOf） */
    val scriptResolvable: Boolean = false,
    /** 客户端直连有歌词接口（见各 PlatformSearchProvider.lyric 覆写） */
    val hasLyric: Boolean = false,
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
        scriptResolvable = true, hasLyric = true,
    ),
    QQ(
        "QQ音乐", "qq",
        searchLevel = PlatformSearchLevel.DEGRADED, resolvable = true, resolveBlocked = true,
        directPlay = true, scriptResolvable = true, hasLyric = true,
        musicIdKind = MusicIdKind.QQ_SONGMID,
    ),
    KUGOU(
        "酷狗音乐", "kugou",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true, resolveBlocked = true,
        directPlay = true, scriptResolvable = true, hasLyric = true,
        musicIdKind = MusicIdKind.KUGOU_HASH,
    ),
    KUWO(
        "酷我音乐", "kuwo",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true,
        scriptResolvable = true, hasLyric = true,
    ),
    JOOX(
        "JOOX", "joox",
        searchLevel = PlatformSearchLevel.DEGRADED, directPlay = true,
    ),
    FANQIE("番茄听书", "fanqie"),
    QISHUI(
        "汽水音乐", "qishui",
        searchLevel = PlatformSearchLevel.FULL, resolvable = true, directPlay = true,
    ),
    BILIBILI(
        "哔哩哔哩", "bilibili",
        searchLevel = PlatformSearchLevel.FULL, resolvable = false, directPlay = true,
    ),
    ;

    /** 客户端能不能搜（完整或降级都算能搜，降级要在 UI 明示字段不全） */
    val searchable: Boolean get() = searchLevel != PlatformSearchLevel.NONE

    /**
     * 平台选择器里的能力说明，与真实能力对齐。
     * 逐平台写死而不是用标志位拼：每个平台的限制形态都不一样，
     * 拼出来的文案迟早和实测对不上（拼过一版「暂不可播放」，直连通了就全错）。
     */
    val capabilityNote: String
        get() = when (this) {
            NETEASE, KUWO -> "可搜索 · 可播放"
            QQ -> "降级搜索（信息不全）· 登录后可直连播放"
            KUGOU -> "可搜索 · 免费曲目可直连播放（付费需 VIP 登录）"
            QISHUI -> "可搜索 · 部分曲目匿名仅试听，登录后直连完整版"
            BILIBILI -> "可搜索 · 可播放（视频音频流，支持多P；Hi-Res 需大会员登录）"
            JOOX -> "需服务区网络+账号：可搜索 · 可直连播放（大陆地区受限）"
            FANQIE -> "未接入（无 Web 面，滑块验证无匿名路径）"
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
