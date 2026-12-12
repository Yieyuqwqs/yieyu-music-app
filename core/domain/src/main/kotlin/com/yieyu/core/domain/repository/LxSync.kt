package com.yieyu.core.domain.repository

import com.yieyu.core.domain.util.CleartextPolicy
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * LX Music 数据同步（lx-music-sync-server 协议）的客户端预留接口。
 *
 * 现状如实说：**只有接口与纯逻辑（地址校验/同步模式/状态），没有真实连接实现**。
 * [UnavailableLxSyncClient] 是唯一实现，调用即报「尚未接通」，绝不假装连上。
 * 协议细节、服务端自建方案与接通前必须实测的清单见仓库根目录
 * `LX-SYNC-SELFHOST.md`。本文件不碰解析/拉流层：同步的只是歌单/收藏的
 * 歌曲引用（平台 + id + 元数据快照），播放仍走既有链路。
 *
 * 协议骨架（上游 lyswhut/lx-music-sync-server，部署/安全见报告）：
 * 1. HTTP 握手：`GET {base}/hello` 探活、`GET {base}/id` 取服务器 id；
 * 2. `POST {base}/ah` 认证协商：首次用「连接码」（服务端给该用户设的密码，
 *    不是软件授权卡密）配对，服务端下发本机专属的 clientId + 密钥；
 *    之后凭这份设备凭据认证，连接码不再保存、不再发送；
 * 3. WebSocket 升级到同一 base 路径，消息经设备密钥 AES 加密、
 *    message2call 风格 RPC；list 模块同步歌单，dislike 模块同步不喜欢规则；
 * 4. 冲突处理是快照三方合并：服务端按设备记上次同步的快照 MD5，
 *    首次同步由用户选 [LxSyncMode]（合并/覆盖方向），之后增量广播。
 */

// ------------------------------------------------------------ 服务器地址

/**
 * 用户填的同步服务器地址（规范化后）。
 *
 * 两种上游形态都认：原版根路径 `https://sync.example.com`（用户靠连接码
 * 本身区分，各用户连接码必须互不相同）；增强版（lxserver）用户路径
 * `https://sync.example.com/user1`（路径即用户名，连接码可重名）。
 * 反代子路径同理保留。地址里不许带账号密码/query/fragment——连接码
 * 只走认证协商，绝不进 URL（URL 会进日志、历史、截图）。
 */
data class LxSyncServerConfig(
    /** 规范化 base：scheme://host[:port][/path]，无尾斜杠 */
    val baseUrl: String,
) {
    val isHttps: Boolean get() = baseUrl.startsWith("https://")
    val host: String get() = URI(baseUrl).host.orEmpty()

    // 握手端点集中在一处派生：将来实测发现用户路径形态的升级路径不同，
    // 只改这里，不散落到调用方。
    val helloUrl: String get() = "$baseUrl/hello"
    val serverIdUrl: String get() = "$baseUrl/id"
    val authUrl: String get() = "$baseUrl/ah"

    /** WebSocket 升级地址：与 base 同路径，http→ws / https→wss */
    val webSocketUrl: String
        get() = "ws" + baseUrl.removePrefix("http")

    /**
     * 明文守卫与全 App 同一口径（[CleartextPolicy]）：本机/局域网 http
     * 自动放行，公网 http 默认拦、用户显式允许才放行。同步流量带歌单
     * 与认证协商，公网明文的风险比直链更大，UI 必须把这条说在前面。
     */
    fun cleartextBlocked(allowCleartext: Boolean): Boolean =
        CleartextPolicy.shouldBlock(isHttps, allowCleartext, host)

    companion object {
        /** 这些尾段是服务端自己的端点/后台，填进来必然连错，直接说清 */
        private val RESERVED_TAILS = setOf("hello", "id", "ah", "admin", "rest")

        /** 解析用户输入；失败原因都是可直接给用户看的人话 */
        fun parse(raw: String): Result<LxSyncServerConfig> {
            val text = raw.trim().trimEnd('/')
            val uri = runCatching { URI(text) }.getOrNull()
                ?: return failure("这个地址认不出来，检查一下有没有打错")
            val scheme = uri.scheme?.lowercase()
            val path = uri.path.orEmpty().trimEnd('/')
            val problem = when {
                text.isEmpty() -> "先填同步服务器地址"
                scheme !in setOf("http", "https") ->
                    "地址要以 http:// 或 https:// 开头（WebSocket 地址会自动换算，不用填 ws://）"
                uri.host.isNullOrBlank() -> "地址里缺主机名或 IP"
                uri.userInfo != null -> "地址里不要带账号密码，连接码在下面单独填"
                uri.rawQuery != null || uri.rawFragment != null ->
                    "地址里不要带 ? 或 # 后面的内容，只填服务器地址本身"
                uri.port !in -1..65535 || uri.port == 0 -> "端口号不对"
                "//" in path -> "地址路径里有双斜杠，检查一下"
                path.substringAfterLast('/').lowercase() in RESERVED_TAILS ->
                    "不要填到 /hello、/admin 这类端点上，只填服务器（或用户路径）地址本身"
                else -> null
            }
            return problem?.let(::failure) ?: Result.success(
                LxSyncServerConfig(
                    baseUrl = buildString {
                        append(scheme).append("://").append(uri.rawAuthority)
                        append(path)
                    },
                ),
            )
        }

        private fun failure(message: String): Result<LxSyncServerConfig> =
            Result.failure(IllegalArgumentException(message))
    }
}

// ------------------------------------------------------------ 同步模式

/**
 * 首次同步（或快照对不上）时让用户选的冲突处理方式。
 * [wireValue] 是 LX 客户端发给服务端的模式名（服务端 TRANS_MODE 再翻译
 * 成它视角的动作）；语义按**本机视角**命名：local = 本机，remote = 服务器。
 * 方向映射接通前须对着上游 constants.ts 实测一遍（见报告清单），
 * 在此之前任何实现都不许凭这张表直接上线覆盖用户歌单。
 */
enum class LxSyncMode(val wireValue: String, val label: String, val destructive: Boolean) {
    MERGE_LOCAL_REMOTE("merge_local_remote", "合并（本机优先）", false),
    MERGE_REMOTE_LOCAL("merge_remote_local", "合并（服务器优先）", false),
    OVERWRITE_LOCAL_REMOTE("overwrite_local_remote", "本机覆盖服务器（保留服务器独有歌单）", false),
    OVERWRITE_REMOTE_LOCAL("overwrite_remote_local", "服务器覆盖本机（保留本机独有歌单）", false),
    OVERWRITE_LOCAL_REMOTE_FULL("overwrite_local_remote_full", "完全以本机为准（删掉服务器其余歌单）", true),
    OVERWRITE_REMOTE_LOCAL_FULL("overwrite_remote_local_full", "完全以服务器为准（删掉本机其余歌单）", true),
    CANCEL("cancel", "取消同步", false),
}

/** 同步模块：list 是歌单/收藏；dislike（不喜欢规则）本 App 暂无对应数据，先只预留 */
enum class LxSyncFeature(val wireValue: String) {
    LIST("list"),
    DISLIKE("dislike"),
}

// ------------------------------------------------------------ 状态与结果

/** 同步状态机：UI 只认这一份，连接实现负责推进，不许 UI 自己猜 */
sealed interface LxSyncState {
    /** 还没填服务器地址 */
    data object NotConfigured : LxSyncState

    /** 已配置、未连接 */
    data object Idle : LxSyncState

    /** 握手/认证协商中 */
    data object Connecting : LxSyncState

    /** 等用户选首次同步方式；带两边规模，UI 把方向说清再让用户拍板 */
    data class AwaitingModeChoice(
        val localPlaylists: Int,
        val localSongs: Int,
        val remotePlaylists: Int,
        val remoteSongs: Int,
    ) : LxSyncState

    /** 正在同步（拉/推/合并） */
    data object Syncing : LxSyncState

    /** 已连通且保持长连接，后续变更实时广播；[lastSyncedAtMs] 为最近一次同步完成时刻 */
    data class Connected(val lastSyncedAtMs: Long) : LxSyncState

    /** 失败如实报：[reason] 给用户看，[retryable] 决定 UI 给不给重试按钮 */
    data class Failed(val reason: String, val retryable: Boolean) : LxSyncState

    /** 协议尚未接通（当前唯一实现的常态），与失败严格区分，不冒充连接中 */
    data class Unsupported(val reason: String) : LxSyncState
}

/** `GET /hello` + `GET /id` 的探活结果：只证明「对面像一台 LX 同步服务器」，不等于已认证 */
data class LxSyncProbeResult(
    val serverId: String?,
    /** 服务器自报名称（若有）；没有就 null，不编 */
    val serverName: String?,
)

/**
 * 配对后服务端下发的设备凭据：之后认证靠它，连接码用完即弃。
 * [key] 是消息加密密钥，存储必须走 Keystore 加密（与平台账号同一口径），
 * 绝不进日志/备份/截图；换服务器或服务器重置后整份作废、重新配对。
 */
data class LxSyncDeviceCredential(
    val serverId: String,
    val clientId: String,
    val key: String,
    val deviceName: String,
)

/** 设备凭据存储接口：实现放 network 层（EncryptedSharedPreferences），域层只认契约 */
interface LxSyncCredentialStore {
    fun load(): LxSyncDeviceCredential?
    fun save(credential: LxSyncDeviceCredential)
    fun clear()
}

// ------------------------------------------------------------ 客户端契约

/**
 * 同步客户端契约。真实实现（OkHttp WebSocket + 加密 RPC）接通时：
 * - 本机数据只经 [LibraryRepository.snapshot] 读、[LibraryRepository.replaceSnapshot]
 *   写（合并结果先算好再整体替换，与 LX 文件导入同一口径），不另开数据通道；
 * - 列表编解码复用 network 层的 LxSyncListCodec / LxPlaylistImport，
 *   不为同步再写第二套 LX 歌曲映射；
 * - 连接码只在 [connect] 的认证协商里用一次，不落盘、不进日志；
 * - 断线重连、重复设备顶替、心跳都归实现管，状态只经 [state] 暴露。
 */
interface LxSyncClient {
    val state: StateFlow<LxSyncState>

    /** 探活：不带连接码，只确认对面是 LX 同步服务器 */
    suspend fun probe(config: LxSyncServerConfig): Result<LxSyncProbeResult>

    /**
     * 连接并同步。[authCode] 仅首次配对需要（已有设备凭据时传空串）；
     * 首次冲突时实现把状态推进到 [LxSyncState.AwaitingModeChoice] 并挂起，
     * 等 [chooseMode] 给出用户选择后继续。成功返回后保持长连接。
     */
    suspend fun connect(config: LxSyncServerConfig, authCode: String): Result<Unit>

    /** 回应 [LxSyncState.AwaitingModeChoice]；非等待态调用是无操作 */
    fun chooseMode(mode: LxSyncMode)

    /** 主动断开（保留设备凭据，下次免连接码重连） */
    suspend fun disconnect()

    /** 解除配对：断开并清掉设备凭据，下次连接需重新输连接码 */
    suspend fun unpair()
}

/**
 * 当前唯一实现：协议未接通，如实报 [LxSyncState.Unsupported]。
 * 存在的意义是让设置页/DI 先按真契约接线、文案先说实话，
 * 而不是先造一个假装连上的开关。真实实现落地后整类删除。
 */
class UnavailableLxSyncClient : LxSyncClient {
    private val reason = "LX 同步协议尚未接通：目前只能用 LX 导出文件导入歌单，" +
        "自建服务器方案见 LX-SYNC-SELFHOST.md"
    override val state: StateFlow<LxSyncState> =
        MutableStateFlow(LxSyncState.Unsupported(reason))

    override suspend fun probe(config: LxSyncServerConfig): Result<LxSyncProbeResult> =
        Result.failure(UnsupportedOperationException(reason))

    override suspend fun connect(config: LxSyncServerConfig, authCode: String): Result<Unit> =
        Result.failure(UnsupportedOperationException(reason))

    override fun chooseMode(mode: LxSyncMode) = Unit

    override suspend fun disconnect() = Unit

    override suspend fun unpair() = Unit
}
