package com.yieyu.core.network

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.ObfuscatedStrings
import com.yieyu.core.network.source.SourceProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网关地址 / 密钥的运行时配置（优先于 BuildConfig 里打包的默认值）。
 *
 * 地址在存储与读取时都会走 [SourceProtocol.normalizeBase]：
 * **用户不用填结尾斜杠**，粘进来带不带 `/api/v0` 都行，没写协议会自动补 `http://`。
 *
 * 网关卡密单独加密存储（gateway_credentials，Keystore 支撑），不与上面
 * 的明文偏好混放：备份白名单读不到它、普通偏好导出也带不走它。
 * 卡密只能由用户自己在设置里填，本类没有任何默认值/内置值。
 */
@Singleton
class RemoteApiSettingsImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteApiSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 卡密的加密存储，首次读写时才打开（Keystore 初始化不挡启动）。
     * 打开失败为 null：读按未填处理（回退 API_KEY），写则明确报错，
     * 绝不悄悄退回明文落盘、也不假装保存成功。
     */
    private val credentialPrefs: SharedPreferences? by lazy { openCredentialPrefs() }

    override fun baseUrl(): String {
        // 只看落盘地址本身算不算用户显式保存（见 storedGatewayCustomized）：
        // 用户显式保存的地址（含 http://127.0.0.1:1101 本地网关）原样生效，
        // 不回落云端；只有旧版出厂预填落盘的那份 127.0.0.1:1101（无显式
        // 标记、无配套密钥配置）才视为未自定义、回落云端默认。
        // 注意不能用 isCustomized() 判定这里：只填了卡密/KEY 的用户
        // isCustomized 为真（防远程覆盖），但落盘的旧预填本地地址
        // 并不因此变成他在用的网关。
        val stored = prefs.getString(KEY_BASE_URL, null)
        return if (stored != null && storedGatewayCustomized()) {
            normalize(stored)
        } else {
            normalize(BuildConfig.MUSIC_API_BASE_URL)
        }
    }

    override fun apiKey(): String =
        cleanCredential(prefs.getString(KEY_API_KEY, null)
            // 构建期注入的默认密钥以编码形态进 BuildConfig（dex 不落明文，见 build.gradle.kts）
            ?: ObfuscatedStrings.decode(BuildConfig.MUSIC_API_KEY_OBFUSCATED))

    override fun gatewayCardKey(): String {
        val stored = cleanCredential(
            credentialPrefs?.getString(KEY_GATEWAY_CARD_KEY, null).orEmpty(),
        )
        // 旧版卡密存在明文 prefs 的 authst 键里（最初能播版本
        // 就是这么存的）：升级后加密存储为空时把旧值搬过来，
        // 否则老用户填过的卡密等于没填、QQ/酷狗恒回 403。
        // 搬完删明文；加密存储不可用时先用旧值不丢卡密。
        val legacy = cleanCredential(prefs.getString(KEY_LEGACY_AUTHST, null).orEmpty())
        if (legacy.isEmpty()) return stored
        if (stored.isNotEmpty()) {
            prefs.edit().remove(KEY_LEGACY_AUTHST).apply()
            return stored
        }
        runCatching { updateGatewayCardKey(legacy) }
            .onSuccess { prefs.edit().remove(KEY_LEGACY_AUTHST).apply() }
        return legacy
    }

    override fun updateGatewayCardKey(value: String) {
        val store = credentialPrefs
            ?: throw IllegalStateException("加密存储不可用，网关卡密未保存（不会明文保存）")
        val cleaned = cleanCredential(value)
        store.edit().apply {
            if (cleaned.isEmpty()) remove(KEY_GATEWAY_CARD_KEY)
            else putString(KEY_GATEWAY_CARD_KEY, cleaned)
        }.apply()
    }

    override fun keyHeader(): String =
        cleanHeaderName(prefs.getString(KEY_HEADER, null) ?: BuildConfig.MUSIC_API_KEY_HEADER)

    override fun keyInQuery(): Boolean =
        prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY)

    /**
     * 用户是否亲手配置过网关（远程配置据此决定能不能覆盖，见
     * ResolveClient 的 effectiveBaseUrl/effectiveApiKey）：改过
     * 地址、或只改了 KEY/卡密/密钥形态，任一成立远程都不许覆盖
     * 用户的 URL 与 KEY——此前只认地址，只填 KEY 的用户会被远程
     * 下发的 KEY 盖掉、卡密还会被发到远程换掉的地址上。
     */
    override fun isCustomized(): Boolean =
        storedGatewayCustomized() || hasStoredCredentialConfig() ||
            gatewayCardKey().isNotEmpty()

    /** 落盘地址本身算不算用户显式保存的网关（旧预填本地地址的识别在此） */
    private fun storedGatewayCustomized(): Boolean = SourceProtocol.isCustomizedGateway(
        storedBase = prefs.getString(KEY_BASE_URL, null),
        explicitSaved = prefs.getBoolean(KEY_BASE_URL_EXPLICIT, false),
        defaultBase = BuildConfig.MUSIC_API_BASE_URL,
        legacyFactoryBase = LEGACY_LOOPBACK_BASE,
        hasExplicitCompanionConfig = hasExplicitCompanionConfig(),
    )

    /**
     * 旧版本已保存用户的补救信号（新版本靠 [KEY_BASE_URL_EXPLICIT] 标记，
     * 不需要猜）：同批落盘的密钥配置与出厂默认不同，说明用户是冲着
     * 这个网关配的——填了本地地址 + 自己的 KEY、改了 KEY_HEADER、
     * 打开了 KEY_IN_QUERY、或开过明文开关，任一成立都算显式配置
     * （卡密除外，理由见 hasStoredCredentialConfig）。
     * 出厂预填落盘的形态是四项全默认，不会误判。
     */
    private fun hasExplicitCompanionConfig(): Boolean =
        hasStoredCredentialConfig() || allowCleartext()

    /**
     * 用户亲手配过的凭据（明文 prefs 部分）：KEY 与出厂默认不同
     * （含亲手清空——清空也是明确选择，不能被远程 KEY 填回去）、
     * 改了 KEY_HEADER、或改了 KEY_IN_QUERY。设置页预填默认值点
     * 保存落盘的是出厂值，全默认不误判。
     *
     * 网关卡密不在这里：它多半是冲云端 IKUN 填的，不能进旧预填
     * 地址的配套补救、把旧落盘的 127.0.0.1:1101 误认成用户在用
     * 的本地网关（见 baseUrl）。但它在 isCustomized 里单独挡
     * 远程覆盖——远程换了地址，卡密就会被发到没配过的服务器上。
     */
    private fun hasStoredCredentialConfig(): Boolean {
        if (prefs.contains(KEY_API_KEY)) {
            val storedKey = cleanCredential(prefs.getString(KEY_API_KEY, null).orEmpty())
            val defaultKey = cleanCredential(
                ObfuscatedStrings.decode(BuildConfig.MUSIC_API_KEY_OBFUSCATED),
            )
            if (storedKey != defaultKey) return true
        }
        val storedHeader = prefs.getString(KEY_HEADER, null)?.trim()
        if (!storedHeader.isNullOrEmpty() &&
            !storedHeader.equals(BuildConfig.MUSIC_API_KEY_HEADER.trim(), ignoreCase = true)
        ) {
            return true
        }
        if (prefs.contains(KEY_IN_QUERY) &&
            prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY) !=
            BuildConfig.MUSIC_API_KEY_IN_QUERY
        ) {
            return true
        }
        return false
    }

    override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) {
        prefs.edit().apply {
            // 地址清空 = 回到默认：以前会把默认地址当"用户自定义"存下来，
            // 之后默认地址变更也跟不上，isCustomized 还一直是 true。
            val normalized = normalize(baseUrl)
            // 空白或与默认相同 = 回到默认：设置页预填默认地址点保存，
            // 不能把默认值当用户自定义落盘（远程改默认跟不上）
            if (baseUrl.isBlank() || normalized == normalize(BuildConfig.MUSIC_API_BASE_URL)) {
                remove(KEY_BASE_URL)
                remove(KEY_BASE_URL_EXPLICIT)
            } else {
                putString(KEY_BASE_URL, normalized)
                // 显式保存标记：区分「用户亲手填的 http://127.0.0.1:1101」
                // 与旧版出厂预填落盘的同名地址——前者必须真正生效、
                // 不回落云端、远程配置不许覆盖（见 isCustomizedGateway）
                putBoolean(KEY_BASE_URL_EXPLICIT, true)
            }
            putString(KEY_API_KEY, cleanCredential(apiKey))
            putString(KEY_HEADER, cleanHeaderName(keyHeader))
            putBoolean(KEY_IN_QUERY, keyInQuery)
        }.apply()
    }

    override fun reset() {
        // 只清解析服务相关配置；网关卡密一并清除（恢复默认 = 回到未填，
        // authst 回退 API_KEY/打包默认），不留一份用户以为已清掉的凭据
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_BASE_URL_EXPLICIT)
            .remove(KEY_API_KEY)
            .remove(KEY_HEADER)
            .remove(KEY_IN_QUERY)
            .remove(KEY_LEGACY_AUTHST)
            .apply()
        credentialPrefs?.edit()?.remove(KEY_GATEWAY_CARD_KEY)?.apply()
    }

    /** 与 PlatformAccountStore 同一套写法：MasterKey AES256_GCM + 键 AES256_SIV / 值 AES256_GCM */
    private fun openCredentialPrefs(): SharedPreferences? {
        fun create(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                CREDENTIAL_PREFS,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
        return runCatching { create() }.getOrElse {
            // Keystore 损坏/备份恢复后密钥对不上时删掉重建（卡密丢了重填，
            // 好过解析设置整个打不开）；重建仍失败返回 null，写路径报错
            runCatching { context.deleteSharedPreferences(CREDENTIAL_PREFS) }
            runCatching { create() }.getOrNull()
        }
    }

    override fun allowCleartext(): Boolean = prefs.getBoolean(KEY_ALLOW_CLEARTEXT, false)

    override fun updateAllowCleartext(value: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_CLEARTEXT, value).apply()
    }

    /**
     * 凭据清洗：去掉首尾空白和内部的控制字符（含换行）。
     * 密钥里混进换行会让 OkHttp 建请求时抛 IllegalArgumentException，
     * 表现成一句莫名其妙的「地址不合法」。
     */
    private fun cleanCredential(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(MAX_CREDENTIAL_LENGTH)

    /** 请求头名必须是合法 token，否则回落默认头名 */
    private fun cleanHeaderName(raw: String): String {
        val name = raw.trim()
        return if (name.isNotEmpty() && name.all { it in HEADER_TOKEN_CHARS }) name else RemoteApiSettings.DEFAULT_KEY_HEADER
    }

    /** 空白/非法一律回落默认；返回的地址**不带**结尾斜杠（拼接由协议层统一负责） */
    private fun normalize(url: String): String {
        val candidate = url.trim().ifBlank { BuildConfig.MUSIC_API_BASE_URL.trim() }
        val normalized = SourceProtocol.normalizeBase(candidate)
        return normalized.ifBlank { DEFAULT_BASE_URL }
    }

    private companion object {
        const val PREFS = "remote_api"

        /** 网关卡密的加密偏好文件（独立于明文 [PREFS]，备份白名单不读） */
        const val CREDENTIAL_PREFS = "gateway_credentials"
        const val KEY_GATEWAY_CARD_KEY = "gateway_card_key"

        /** 旧版明文卡密键（authst），仅作升级迁移读取，搬完即删 */
        const val KEY_LEGACY_AUTHST = "authst"

        const val KEY_BASE_URL = "base_url"

        /** BASE_URL 是用户显式保存的（update 写入）；旧版落盘没有这个键 */
        const val KEY_BASE_URL_EXPLICIT = "base_url_explicit"
        const val KEY_API_KEY = "api_key"
        const val KEY_HEADER = "key_header"
        const val KEY_IN_QUERY = "key_in_query"

        /**
         * 公网明文 http 开关：默认关。只管网关接口请求（CleartextGuard），
         * 不管已取到直链的拉流（旧版口径，http 直链直接播）；
         * 本机/局域网 http 自动放行不看它（见 CleartextPolicy）。
         */
        const val KEY_ALLOW_CLEARTEXT = "allow_cleartext"

        /**
         * 默认解析服务。
         *
         * 以前默认是本机 LX-Source 网关（`http://127.0.0.1:1101`），
         * 但手机上没有那个网关，装完就是"连不上解析服务" —— 这才是"放不了歌"最省事的复现条件。
         * 现在默认直接指向实测可用的云端解析服务；要用自建网关再在设置里改。
         */
        const val DEFAULT_BASE_URL = "https://c.wwwweb.top"

        /** 旧版出厂默认（本机 LX-Source 网关），仅作迁移识别 */
        const val LEGACY_LOOPBACK_BASE = "http://127.0.0.1:1101"

        const val MAX_CREDENTIAL_LENGTH = 1024
        val HEADER_TOKEN_CHARS: Set<Char> =
            (('a'..'z') + ('A'..'Z') + ('0'..'9') + "!#\$%&'*+-.^_`|~".toList()).toSet()
    }
}
