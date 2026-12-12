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
        val stored = prefs.getString(KEY_BASE_URL, null)
        // 旧版出厂默认是本机网关 http://127.0.0.1:1101，老用户 prefs 里
        // 落盘的这份跨升级保留：手机上没这个服务、明文守卫还默认拦截，
        // 网关恒失败且看起来像解析全灭。未开明文时视为未自定义回落云端
        // 默认；真在用本机网关的用户开了明文开关，不受影响。
        if (stored != null && normalize(stored) == LEGACY_LOOPBACK_BASE && !allowCleartext()) {
            return normalize(BuildConfig.MUSIC_API_BASE_URL)
        }
        return normalize(stored ?: BuildConfig.MUSIC_API_BASE_URL)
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

    override fun isCustomized(): Boolean {
        val stored = prefs.getString(KEY_BASE_URL, null) ?: return false
        val normalized = normalize(stored)
        // 与当前默认相同的值不算用户自定义：远程配置改默认时应能跟上，
        // 设置页也不该误报已自定义（update() 也不会把默认值落盘）
        if (normalized == normalize(BuildConfig.MUSIC_API_BASE_URL)) return false
        // 旧默认 loopback 与 baseUrl() 同一套判定：没开明文时它是旧版
        // 落盘的出厂默认（baseUrl 已回落云端），不算自定义、远程可覆盖；
        // 开了明文说明用户真在用本机自建网关，算自定义、远程不许盖。
        if (normalized == LEGACY_LOOPBACK_BASE) return allowCleartext()
        return true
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
            } else {
                putString(KEY_BASE_URL, normalized)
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
        const val KEY_API_KEY = "api_key"
        const val KEY_HEADER = "key_header"
        const val KEY_IN_QUERY = "key_in_query"

        /** 明文 http 开关：默认关，用户显式打开才放行（见 CleartextGuard） */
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
