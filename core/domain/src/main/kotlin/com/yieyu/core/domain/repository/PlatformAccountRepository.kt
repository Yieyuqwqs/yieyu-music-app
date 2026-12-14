package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.OnlinePlaylist
import kotlinx.coroutines.flow.StateFlow

/** 登录方式：跳转官方网页登录 / 扫码登录，两种都给用户选（按平台能力） */
enum class PlatformLoginMethod { WEB, QR }

/**
 * 每个平台的登录能力（2026-12-11 调研+匿名实测，见实现注释）。
 * 没有的能力不给按钮，不留假入口。
 */
data class PlatformLoginCapability(
    val methods: Set<PlatformLoginMethod>,
    /** 行内说明：地区限定 / 实验性 / 无可用路径等如实标注 */
    val note: String? = null,
)

fun MusicPlatform.loginCapability(): PlatformLoginCapability = when (this) {
    MusicPlatform.NETEASE, MusicPlatform.QQ, MusicPlatform.KUGOU, MusicPlatform.BILIBILI ->
        PlatformLoginCapability(setOf(PlatformLoginMethod.WEB, PlatformLoginMethod.QR))
    MusicPlatform.KUWO ->
        PlatformLoginCapability(setOf(PlatformLoginMethod.WEB), "无公开扫码登录")
    MusicPlatform.QISHUI ->
        PlatformLoginCapability(
            setOf(PlatformLoginMethod.QR),
            "实验性：无官方网页版，扫码可能触发验证码",
        )
    MusicPlatform.JOOX ->
        PlatformLoginCapability(setOf(PlatformLoginMethod.WEB), "地区限定（港/东南亚），大陆大概率登了也用不了")
    MusicPlatform.FANQIE ->
        PlatformLoginCapability(emptySet(), "无可用登录路径（无官方网页版）")
}

enum class PlatformAccountState { LOGGED_OUT, LOGGED_IN, EXPIRED }

/**
 * 登录凭据的用途（2026-12-14 夜雨拍板吸收 MPDL 凭据用途分离）：
 * 每平台两个开关，用户决定登录态能被拿去干什么。
 * - [SYNC_PLAYLISTS] 仅同步歌单：个人歌单拉取/导入，以及搜索完整度
 *   这类账号元数据（QQ 全量搜索）；关掉后同步入口如实报错。
 * - [RESOLVE] 用于解析：直连通道拿登录态取播放直链（QQ musickey、
 *   酷狗 VIP、汽水完整版、哔哩 Hi-Res、JOOX）；关掉后直连按匿名走，
 *   解析序列其余通道（网关/脚本）本就拿不到 cookie，不受影响。
 * 账号探活（昵称/过期标记）是登录态维护本身，不归任一用途门控。
 */
enum class CredentialPurpose { SYNC_PLAYLISTS, RESOLVE }

/**
 * 「用于解析」用途对这个平台是否真有消费方：只有直连解析通道
 * （[MusicPlatform.directPlay]）拿登录态取链。网易云/酷我无直连，
 * 解析走网关/脚本（本就拿不到 cookie），开关拨动无任何效果——
 * 设置页据此不展示可拨开关、明确标注不适用，不留假开关。
 */
val MusicPlatform.resolveCredentialApplicable: Boolean get() = directPlay

/**
 * 一平台的凭据用途开关。默认双开 = 现状：登录态此前已用于直连解析
 * 且真机验证过（QQ 直连等），新开关只给用户关的权利，
 * 不悄悄改变已验证行为；用户关掉哪项，哪项立刻按匿名/不可用走。
 */
data class CredentialUse(
    val allowSyncPlaylists: Boolean = true,
    val allowResolve: Boolean = true,
) {
    fun allows(purpose: CredentialPurpose): Boolean = when (purpose) {
        CredentialPurpose.SYNC_PLAYLISTS -> allowSyncPlaylists
        CredentialPurpose.RESOLVE -> allowResolve
    }
}

/**
 * 账号候选能不能进解析序列（单点派生，禁止各处手写
 * `isLoggedIn && allowResolve`）：已登录 && 用途允许解析 &&
 * 该平台有直连解析实现。计划生成（账号候选入列）与直连执行
 * （登录权益路径）共用这一处判定，口径永远一致。
 */
fun canResolve(account: PlatformAccount?, use: CredentialUse): Boolean =
    account != null && account.isLoggedIn && use.allowResolve &&
        account.platform.directPlay

data class PlatformAccount(
    val platform: MusicPlatform,
    val state: PlatformAccountState = PlatformAccountState.LOGGED_OUT,
    val nickname: String? = null,
    val loginAtMs: Long = 0L,
) {
    val isLoggedIn: Boolean get() = state == PlatformAccountState.LOGGED_IN
}

/** 登录失败（人话原因，可直接给用户看）；不带 cookie/密钥等敏感内容 */
class PlatformLoginException(message: String) : Exception(message)

/**
 * 一次扫码登录会话。[qrContent] 是要编码成二维码的文本（本地生成图片），
 * [qrPng] 是平台直接返回的二维码图片（QQ）；两者至少一个非空。
 * [token]/[extra] 是轮询凭据，只活在内存里，不落盘、不进日志、不进 UI；
 * 因实现位于 core:network（跨模块），属性必须 public，调用方不得展示/记录。
 */
class QrLoginSession(
    val platform: MusicPlatform,
    val qrContent: String?,
    val qrPng: ByteArray?,
    val token: String,
    val extra: Map<String, String> = emptyMap(),
)

sealed interface QrPollResult {
    data object Waiting : QrPollResult
    data object Scanned : QrPollResult
    data object Expired : QrPollResult
    data class Success(val account: PlatformAccount) : QrPollResult
    data class Failed(val message: String) : QrPollResult
}

/**
 * 平台账号登录。
 *
 * 红线：
 * - 密码只进各平台官方页面，本 App 不接触、不保存密码；
 * - 登录 cookie 只加密保存在本机，不上传、不进备份、不写日志；
 * - cookie 只发往平台自有域名，绝不带去解析网关 / CDN；
 * - 登录只解锁客户端直连能力（搜索完整度、个人歌单），
 *   不改变解析服务的 403（cookie 不出设备，网关拿不到）。
 */
interface PlatformAccountRepository {

    /** 全部平台账号状态（未登录的平台也在表里） */
    val accounts: StateFlow<Map<MusicPlatform, PlatformAccount>>

    /** 跳转登录的官方页面地址；该平台不支持跳转登录时为 null */
    fun webLoginUrl(platform: MusicPlatform): String?

    /** 内嵌登录页 域名白名单（后缀匹配）：官方登录页会跳的域名全集 */
    fun webLoginDomains(platform: MusicPlatform): List<String>

    /** 内嵌登录页 提取到的 cookie 串里是否已含该平台的登录关键 cookie */
    fun hasLoginCookie(platform: MusicPlatform, cookieHeader: String): Boolean

    /**
     * 跳转登录完成：校验并保存 cookie，顺带探昵称。
     * cookie 里没有登录关键字段时抛 [PlatformLoginException]。
     */
    suspend fun completeWebLogin(platform: MusicPlatform, cookieHeader: String): PlatformAccount

    /** 发起扫码登录；失败抛 [PlatformLoginException] */
    suspend fun startQrLogin(platform: MusicPlatform): QrLoginSession

    /** 轮询一次扫码状态；成功时已保存登录态 */
    suspend fun pollQrLogin(session: QrLoginSession): QrPollResult

    /** 轻量账号接口探活：更新昵称 / 标记过期；网络失败不误判过期 */
    suspend fun refreshAccount(platform: MusicPlatform): PlatformAccount

    /** 退出：删加密存储（内嵌登录页 cookie 由 UI 层同步清） */
    suspend fun logout(platform: MusicPlatform)

    /**
     * 登录后「我的歌单」（我喜欢/自建/收藏夹）入口：
     * 网易云/QQ/酷狗/酷我/哔哩。未登录/不支持的平台抛
     * [PlatformLoginException]（人话原因）；拿到的是歌单元数据，
     * 点开走既有歌单导入链路拉曲目（导入本机后可直接播）。
     */
    suspend fun myPlaylists(platform: MusicPlatform): List<OnlinePlaylist>

    /** 该平台凭据用途开关（未设置过 = 双开现状，见 [CredentialUse]） */
    fun credentialUse(platform: MusicPlatform): CredentialUse

    /** 全部平台用途开关（设置页观察用，未设置的平台也在表里） */
    val credentialUses: StateFlow<Map<MusicPlatform, CredentialUse>>

    /** 改用途开关并落盘；只影响之后请求，不动已登录状态本身 */
    fun setCredentialUse(platform: MusicPlatform, use: CredentialUse)
}
