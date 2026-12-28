package com.yieyu.core.network

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.source.SourceProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 夜雨解析配置：默认内置公开服务，亲手填的自定义网关不覆盖。 */
@Singleton
class RemoteApiSettingsImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteApiSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 卡密的加密存储，首次读写时才打开（Keystore 初始化不挡启动）。打开失败为 null：
     * 读按未填处理（回退 API_KEY），写则明确报错，绝不悄悄退回明文落盘、也不假装保存成功。 */
    private val credentialPrefs: SharedPreferences? by lazy { openCredentialPrefs() }

    override fun baseUrl(): String = selection().baseUrl

    override fun apiKey(): String = selection().apiKey

    override fun customBaseUrl(): String =
        selection().takeIf { it.customized }?.baseUrl.orEmpty()

    override fun customApiKey(): String =
        selection().takeIf { it.customized }?.apiKey.orEmpty()

    override fun usesBuiltInGateway(): Boolean = selection().builtIn

    private fun selection(): SourceProtocol.GatewaySelection =
        SourceProtocol.effectiveGateway(
            storedBase = prefs.getString(KEY_BASE_URL, null),
            explicitSaved = prefs.getBoolean(KEY_BASE_URL_EXPLICIT, false),
            factoryBase = ExternalStrings.baseUrl,
            legacyBase = LEGACY_LOOPBACK_BASE,
            publicBase = DEFAULT_BASE_URL,
            legacyPublicBase = LEGACY_DOMAIN_BASE_URL,
            publicToken = DEFAULT_API_KEY,
            storedApiKey = prefs.contains(KEY_API_KEY).takeIf { it }
                ?.let { cleanCredential(prefs.getString(KEY_API_KEY, null).orEmpty()) },
            hasCompanionConfig = hasExplicitCompanionConfig() ||
                gatewayCardKey().isNotEmpty(),
            // 旧 8080 内置预填（IP 与域名）迁到 18083 自有协议；带凭据的亲手自定义不覆盖
            legacyPublicBases = setOf(
                SensitiveStrings.legacyPublicGatewayBase,
                LEGACY_DOMAIN_BASE_URL,
            ),
        )

    override fun gatewayCardKey(): String = cleanCredential(
        credentialPrefs?.getString(KEY_GATEWAY_CARD_KEY, null).orEmpty(),
    )

    override fun updateGatewayCardKey(value: String) {
        val store = credentialPrefs
            ?: throw IllegalStateException("加密存储不可用，夜雨解析卡密未保存（不会明文保存）")
        val cleaned = cleanCredential(value)
        store.edit().apply {
            cleaned.takeIf { it.isNotEmpty() }
                ?.let { putString(KEY_GATEWAY_CARD_KEY, it) }
                ?: remove(KEY_GATEWAY_CARD_KEY)
        }.apply()
    }

    override fun keyHeader(): String =
        cleanHeaderName(prefs.getString(KEY_HEADER, null) ?: ExternalStrings.keyHeader)

    override fun keyInQuery(): Boolean =
        prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY)

    override fun isCustomized(): Boolean = selection().customized

    /** 旧版本已保存用户的补救信号：配套密钥配置与出厂默认不同，
     * 说明旧预填地址是冲着用户自己的网关配的，不能迁移到内置服务。 */
    private fun hasExplicitCompanionConfig(): Boolean =
        hasStoredCredentialConfig() || allowCleartext()

    /** 用户亲手配过的凭据（明文 prefs 部分）：KEY 与出厂默认不同（含亲手清空——清空也是明确选择，
     * 不能被远程 KEY 填回去）、改了 KEY_HEADER、或改了 KEY_IN_QUERY。 */
    private fun hasStoredCredentialConfig(): Boolean {
        val keyDiffers = prefs.contains(KEY_API_KEY) &&
            cleanCredential(prefs.getString(KEY_API_KEY, null).orEmpty()) !=
            cleanCredential(
                ExternalStrings.apiKey,
            )
        val storedHeader = prefs.getString(KEY_HEADER, null)?.trim()
        val headerDiffers = !storedHeader.isNullOrEmpty() &&
            !storedHeader.equals(
                ExternalStrings.keyHeader.trim(), ignoreCase = true,
            )
        val inQueryDiffers = prefs.contains(KEY_IN_QUERY) &&
            prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY) !=
            BuildConfig.MUSIC_API_KEY_IN_QUERY
        return keyDiffers || headerDiffers || inQueryDiffers
    }

    override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) {
        prefs.edit().apply {
            // 地址清空 = 回到内置服务；填旧出厂地址也按没填处理
            val normalized = SourceProtocol.normalizeBase(baseUrl.trim())
            val custom = normalized.takeIf {
                it.isNotBlank() &&
                    it != SourceProtocol.normalizeBase(ExternalStrings.baseUrl)
            }
            custom?.let {
                putString(KEY_BASE_URL, it)
                // 显式标记区分亲手填的旧预填地址与出厂落盘的同名地址
                putBoolean(KEY_BASE_URL_EXPLICIT, true)
            }
            listOf(KEY_BASE_URL, KEY_BASE_URL_EXPLICIT)
                .takeIf { custom == null }?.forEach(::remove)
            putString(KEY_API_KEY, cleanCredential(apiKey))
            putString(KEY_HEADER, cleanHeaderName(keyHeader))
            putBoolean(KEY_IN_QUERY, keyInQuery)
        }.apply()
    }

    override fun reset() {
        // 只清自定义网关配置；卡密一并清除，回到内置夜雨解析
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_BASE_URL_EXPLICIT)
            .remove(KEY_API_KEY)
            .remove(KEY_HEADER)
            .remove(KEY_IN_QUERY)
            .remove(KEY_ALLOW_CLEARTEXT)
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

    override fun allowScriptPrivateNetwork(): Boolean =
        prefs.getBoolean(KEY_ALLOW_SCRIPT_PRIVATE, false)

    override fun updateAllowScriptPrivateNetwork(value: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_SCRIPT_PRIVATE, value).apply()
    }

    /** 凭据清洗：去掉首尾空白和内部的控制字符（含换行）。密钥里混进换行会让 OkHttp 建请求时抛
     * IllegalArgumentException，表现成一句莫名其妙的「地址不合法」。 */
    private fun cleanCredential(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(MAX_CREDENTIAL_LENGTH)

    /** 请求头名必须是合法 token，否则回落默认头名 */
    private fun cleanHeaderName(raw: String): String {
        val name = raw.trim()
        return name.takeIf {
            it.isNotEmpty() && it.all { char -> char in HEADER_TOKEN_CHARS }
        } ?: RemoteApiSettings.DEFAULT_KEY_HEADER
    }

    private companion object {
        const val PREFS = "remote_api"

        /** 网关卡密的加密偏好文件（独立于明文 [PREFS]，备份白名单不读） */
        const val CREDENTIAL_PREFS = "gateway_credentials"
        const val KEY_GATEWAY_CARD_KEY = "gateway_card_key"

        const val KEY_BASE_URL = "base_url"

        /** BASE_URL 是用户显式保存的（update 写入）；旧版落盘没有这个键 */
        const val KEY_BASE_URL_EXPLICIT = "base_url_explicit"
        const val KEY_API_KEY = "api_key"
        const val KEY_HEADER = "key_header"
        const val KEY_IN_QUERY = "key_in_query"

        /** 公网明文 http 开关：默认关。 */
        const val KEY_ALLOW_CLEARTEXT = "allow_cleartext"

        /** 脚本访问局域网开关：默认关。 */
        const val KEY_ALLOW_SCRIPT_PRIVATE = "allow_script_private_network"

        val DEFAULT_BASE_URL: String get() = SensitiveStrings.publicGatewayBase

        val DEFAULT_API_KEY: String get() = SensitiveStrings.publicGatewayToken

        /** 旧版出厂预填与凭据型自定义配置的原配对地址 */
        val LEGACY_LOOPBACK_BASE: String get() = SensitiveStrings.legacyLoopbackGateway

        val LEGACY_DOMAIN_BASE_URL: String get() =
            SensitiveStrings.legacyDomainGatewayBase

        const val MAX_CREDENTIAL_LENGTH = 1024
        val HEADER_TOKEN_CHARS: Set<Char> =
            (('a'..'z') + ('A'..'Z') + ('0'..'9') + "!#\$%&'*+-.^_`|~".toList()).toSet()
    }
}
