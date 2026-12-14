package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality

/**
 * 解析器声明式模型（逻辑层）：每个解析器自己声明 id/平台面/音质面/
 * 设置字段，设置页下一批按声明渲染，本批先把模型、计划与文案数据
 * 收成单一事实源——平台支持面不再在设置页手写列表与能力标记漂移。
 *
 * id 形态（计划/日志/持久化共用）：
 * - `account:<platform>` 账号直连（已登录且用途允许时占直连槽位）
 * - `direct-anon:<platform>` 匿名直连
 * - `gateway` 解析网关
 * - `script:<id>` 某份 JS 自定义源脚本（聚合槽位 id 为 `script`）
 */
object ResolverIds {
    const val GATEWAY: String = "gateway"
    const val SCRIPT: String = "script"
    const val ACCOUNT: String = "account"
    const val DIRECT_ANON: String = "direct-anon"

    fun account(platform: MusicPlatform): String =
        "$ACCOUNT:${platform.apiValue}"

    fun directAnon(platform: MusicPlatform): String =
        "$DIRECT_ANON:${platform.apiValue}"

    fun script(scriptId: String): String = "$SCRIPT:$scriptId"

    /** id 的种类段（冒号前）；具体 id 与槽位 id 同种类 */
    fun kindOf(resolverId: String): String = resolverId.substringBefore(':')

    /** id 对应的执行通道；认不出的 id 返回 null（脏数据不假装能跑） */
    fun channelOf(resolverId: String): ResolveChannel? =
        when (kindOf(resolverId)) {
            GATEWAY -> ResolveChannel.GATEWAY
            SCRIPT -> ResolveChannel.CUSTOM
            ACCOUNT, DIRECT_ANON -> ResolveChannel.DIRECT
            else -> null
        }
}

/** 解析器设置字段类型：设置页按类型选控件（下一批），本批只声明 */
enum class SettingType { TEXT, SECRET, URI, BOOLEAN }

/**
 * 一个解析器设置字段的声明。
 *
 * [required] 无条件必填；[requiredForPlatforms] 只对这些平台必填
 * （网关卡密：QQ/酷狗经网关取链要卡密，网易云/酷我不要）；
 * [warning] 缺失时的警告文案，[missingRequired] 命中时由 UI 展示。
 * [defaultValue] 是声明默认值（BOOLEAN 用 "true"/"false"），
 * 无声明默认（内置默认/留空合法）为 null。
 */
data class SettingDef(
    val key: String,
    val label: String,
    val type: SettingType,
    val required: Boolean = false,
    val requiredForPlatforms: Set<MusicPlatform> = emptySet(),
    val defaultValue: String? = null,
    val warning: String? = null,
)

/**
 * 一个解析器的完整声明：[platforms] 是它真能解析的平台面，
 * [qualities] 是它能试的音质面，[settings] 是它的设置字段。
 * 平台面由平台能力标记派生（见 [ResolverDescriptors]），
 * 脚本描述符由 inited 声明生成（customsource 模块），不手写。
 */
data class ResolverDescriptor(
    val id: String,
    val label: String,
    val description: String,
    val platforms: Set<MusicPlatform>,
    val qualities: List<AudioQuality>,
    val settings: List<SettingDef>,
)

/**
 * 当前值下缺失的必填字段（纯函数）：无条件必填、或对 [platform]
 * 必填的字段，值为空白即缺失。[values] 传字段的**有效值**——
 * 网关卡密留空时 authst 回退 API_KEY，调用方把有效值放进来，
 * 已回退的不误报警告。platform 为 null 时只判无条件必填。
 */
fun missingRequired(
    descriptor: ResolverDescriptor,
    values: Map<String, String?>,
    platform: MusicPlatform?,
): List<SettingDef> = descriptor.settings.filter { setting ->
    (setting.required || platform in setting.requiredForPlatforms) &&
        values[setting.key].isNullOrBlank()
}

/**
 * 内置解析器描述符。平台面全部由 [MusicPlatform] 能力标记派生，
 * 与 [ResolvePlan] 的 supportsChannel 同一事实源，消除设置页
 * 手写平台列表与真实支持面的漂移。
 */
object ResolverDescriptors {

    /**
     * 解析网关（IKUN 系 / 自建 LX-Source 本地网关）：六字段与现行
     * 设置页一一对应。卡密只对 QQ/酷狗必填（经网关取链被要求
     * 卡密、留空大概率 403），网易云/酷我不警告。
     */
    val gateway: ResolverDescriptor = ResolverDescriptor(
        id = ResolverIds.GATEWAY,
        label = "IKUN / 本地网关解析",
        description = "上面的 BASE_URL 解析服务（IKUN 系或自建 LX-Source 本地网关）；" +
            "汽水仅 IKUN 系有映射且网关链加密不可播，LX 本地网关无汽水映射",
        platforms = MusicPlatform.entries.filter { it.resolvable }.toSet(),
        qualities = AudioQuality.entries,
        settings = listOf(
            SettingDef(
                key = "baseUrl",
                label = "BASE_URL（解析服务地址）",
                type = SettingType.URI,
            ),
            SettingDef(
                key = "allowCleartext",
                label = "ALLOW_HTTP（允许明文 http）",
                type = SettingType.BOOLEAN,
                defaultValue = "false",
                warning = "公网 http 不加密，直链可能被中间人替换；" +
                    "本地/局域网网关自动放行，不用打开",
            ),
            SettingDef(
                key = "apiKey",
                label = "API_KEY（解析服务密钥）",
                type = SettingType.SECRET,
            ),
            SettingDef(
                key = "gatewayCardKey",
                label = "网关卡密（QQ/酷狗等取链被要求卡密时填）",
                type = SettingType.SECRET,
                requiredForPlatforms = setOf(
                    MusicPlatform.QQ, MusicPlatform.KUGOU,
                ),
                warning = "QQ/酷狗经网关取链需要卡密，留空大概率回 403" +
                    "（已填 API_KEY 时作 authst 回退）；卡密加密存本机，" +
                    "不进备份/日志，只发给配置的解析网关",
            ),
            SettingDef(
                key = "keyHeader",
                label = "KEY_HEADER（仅 LX-Source 网关用）",
                type = SettingType.TEXT,
                defaultValue = RemoteApiSettings.DEFAULT_KEY_HEADER,
            ),
            SettingDef(
                key = "keyInQuery",
                label = "KEY_IN_QUERY",
                type = SettingType.BOOLEAN,
                defaultValue = "false",
            ),
        ),
    )

    /** 直连聚合描述符（设置页通道文案）：平台面 = 有直连实现的平台 */
    val direct: ResolverDescriptor = ResolverDescriptor(
        id = ResolverIds.DIRECT_ANON,
        label = "个人账号解析（平台直连）",
        description = "客户端直连平台官方接口取链，匿名优先、登录只作增强" +
            "（QQ 需登录，JOOX 需服务区网络+账号）；网易云/酷我不走此通道",
        platforms = MusicPlatform.entries.filter { it.directPlay }.toSet(),
        qualities = AudioQuality.entries,
        settings = emptyList(),
    )

    /** 脚本聚合描述符（设置页通道文案）：单脚本描述符由 inited 声明生成 */
    val script: ResolverDescriptor = ResolverDescriptor(
        id = ResolverIds.SCRIPT,
        label = "自定义源脚本",
        description = "LX 格式 JS 自定义音源（下方文件/在线链接导入，沙箱运行、只许联网）；" +
            "实际能解析哪些平台取决于导入的脚本声明",
        platforms = MusicPlatform.entries.filter { it.scriptResolvable }.toSet(),
        qualities = AudioQuality.entries,
        settings = emptyList(),
    )

    /** 通道聚合描述符：设置页文案数据层从这里取，不再手写平台列表 */
    fun forChannel(channel: ResolveChannel): ResolverDescriptor =
        when (channel) {
            ResolveChannel.DIRECT -> direct
            ResolveChannel.GATEWAY -> gateway
            ResolveChannel.CUSTOM -> script
        }

    /**
     * 某平台的账号直连描述符：settings 就是凭据用途双开关，
     * 默认双开 = 已验证现状（见 [CredentialUse]）。
     */
    fun account(platform: MusicPlatform): ResolverDescriptor =
        ResolverDescriptor(
            id = ResolverIds.account(platform),
            label = "${platform.label}账号直连",
            description = "用已登录的${platform.label}账号直连官方接口取链；" +
                "凭据只发平台自有域名，绝不发解析网关/脚本",
            platforms = setOf(platform),
            qualities = AudioQuality.entries,
            settings = listOf(
                SettingDef(
                    key = "allowSyncPlaylists",
                    label = "仅同步歌单",
                    type = SettingType.BOOLEAN,
                    defaultValue = "true",
                ),
                SettingDef(
                    key = "allowResolve",
                    label = "用于解析",
                    type = SettingType.BOOLEAN,
                    defaultValue = "true",
                ),
            ),
        )

    /** 某平台的匿名直连描述符：无设置字段，匿名优先 */
    fun directAnon(platform: MusicPlatform): ResolverDescriptor =
        ResolverDescriptor(
            id = ResolverIds.directAnon(platform),
            label = "${platform.label}匿名直连",
            description = "客户端直连${platform.label}官方接口取链，不带登录凭据",
            platforms = setOf(platform),
            qualities = AudioQuality.entries,
            settings = emptyList(),
        )
}
