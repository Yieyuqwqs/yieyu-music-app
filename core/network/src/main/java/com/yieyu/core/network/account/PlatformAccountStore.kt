package com.yieyu.core.network.account

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.CredentialUse
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccount
import com.yieyu.core.domain.repository.PlatformAccountState
import com.yieyu.core.domain.repository.canResolve as domainCanResolve
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** cookie 串的纯函数工具（可单测）：解析 / 合并 Set-Cookie / 拼回请求头 */
internal object CookieHeaders {

    /** "a=1; b=2" → 有序 map；同名后者覆盖 */
    fun parse(header: String?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        header?.split(';')?.forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isNotEmpty()) out[name] = value
            }
        }
        return out
    }

    /**
     * 把响应 Set-Cookie 头合并进现有 cookie。只取 name=value 段，
     * 属性（Domain/Path/Expires…）不进请求头；值为空或已过期删除指令视为删 cookie。
     */
    fun merge(
        existing: String?,
        setCookieHeaders: List<String>,
    ): String {
        val map = parse(existing)
        for (header in setCookieHeaders) {
            val first = header.substringBefore(';')
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            val name = first.substring(0, eq).trim()
            val value = first.substring(eq + 1).trim()
            val deleted = value.isEmpty() || value == "deleted" ||
                header.contains("Max-Age=0", ignoreCase = true)
            if (deleted) map.remove(name) else map[name] = value
        }
        return format(map)
    }

    fun format(map: Map<String, String>): String =
        map.entries.joinToString("; ") { "${it.key}=${it.value}" }

    fun value(header: String?, name: String): String? =
        parse(header)[name]?.takeIf { it.isNotEmpty() }
}

/**
 * 平台账号登录态的唯一存储：EncryptedSharedPreferences（Keystore 支撑），
 * 单独一个文件，与普通偏好/备份完全隔离（备份白名单根本不读它）。
 *
 * cookie 只通过 [cookieHeaderFor] 按 host 后缀白名单 + https 才发得出去；
 * 解析网关 / CDN / 明文 http 永远拿不到。
 */
@Singleton
class PlatformAccountStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs: SharedPreferences? = openPrefs()

    private val _accounts = MutableStateFlow(loadAll())
    val accounts: StateFlow<Map<MusicPlatform, PlatformAccount>> = _accounts.asStateFlow()

    private val _credentialUses = MutableStateFlow(loadCredentialUses())
    val credentialUses: StateFlow<Map<MusicPlatform, CredentialUse>> =
        _credentialUses.asStateFlow()

    /** 用途开关：未设置过双开（现状）；退出登录不清它（用户偏好不是凭据） */
    fun credentialUse(platform: MusicPlatform): CredentialUse =
        _credentialUses.value[platform] ?: CredentialUse()

    fun setCredentialUse(platform: MusicPlatform, use: CredentialUse) {
        prefs?.edit()?.apply {
            putBoolean(key(platform, "use.sync"), use.allowSyncPlaylists)
            putBoolean(key(platform, "use.resolve"), use.allowResolve)
            apply()
        }
        _credentialUses.value = _credentialUses.value + (platform to use)
    }

    /**
     * 按用途取 cookie：用途被用户关掉就当没有登录态（匿名走），
     * 这是解析/同步两条路共用的唯一门控点，不许各调用方自己记。
     */
    fun cookieForPurpose(platform: MusicPlatform, purpose: CredentialPurpose): String? =
        when {
            credentialUse(platform).allows(purpose) -> cookie(platform)
            else -> null
        }

    private fun loadCredentialUses(): Map<MusicPlatform, CredentialUse> =
        MusicPlatform.entries.associateWith { platform ->
            CredentialUse(
                allowSyncPlaylists = prefs?.getBoolean(
                    key(platform, "use.sync"), true,
                ) ?: true,
                allowResolve = prefs?.getBoolean(
                    key(platform, "use.resolve"), true,
                ) ?: true,
            )
        }

    fun account(platform: MusicPlatform): PlatformAccount =
        _accounts.value[platform] ?: PlatformAccount(platform)

    /**
     * 账号候选能不能进解析序列：domain 单点派生
     * （已登录 && allowResolve && 有直连），计划与直连共用。
     */
    fun canResolve(platform: MusicPlatform): Boolean =
        domainCanResolve(account(platform), credentialUse(platform))

    /** 原始 cookie 串：私有，外部只能按用途/探活/白名单三条门拿 */
    private fun cookie(platform: MusicPlatform): String? =
        prefs?.getString(key(platform, "cookie"), null)?.takeIf { it.isNotBlank() }

    /**
     * 探活专用 cookie（登录态维护本身，不归用途门控，见
     * CredentialPurpose 注释）：只许 PlatformLoginClient.refreshAccount
     * 用，Python 守卫钉死调用方，解析/同步路径不许借道。
     */
    internal fun cookieForProbe(platform: MusicPlatform): String? =
        cookie(platform)

    /**
     * 附属标识（网易云 uid / QQ uin 等，非凭据本身）：必带用途，
     * 用途被关就当没有——标识与 cookie 同门，不许绕过用途开关
     * 拿账号 id 去拼请求。
     */
    fun extra(
        platform: MusicPlatform,
        name: String,
        purpose: CredentialPurpose,
    ): String? = when {
        credentialUse(platform).allows(purpose) -> extraRaw(platform, name)
        else -> null
    }

    /** 探活专用附属标识：同 [cookieForProbe]，只许探活路径用 */
    internal fun extraForProbe(platform: MusicPlatform, name: String): String? =
        extraRaw(platform, name)

    private fun extraRaw(platform: MusicPlatform, name: String): String? =
        prefs?.getString(key(platform, "x.$name"), null)?.takeIf { it.isNotBlank() }

    fun save(
        platform: MusicPlatform,
        cookie: String,
        nickname: String?,
        extras: Map<String, String> = emptyMap(),
    ) {
        val now = System.currentTimeMillis()
        prefs?.edit()?.apply {
            putString(key(platform, "cookie"), cookie)
            putString(key(platform, "nickname"), nickname)
            putLong(key(platform, "loginAt"), now)
            putBoolean(key(platform, "expired"), false)
            extras.forEach { (k, v) -> putString(key(platform, "x.$k"), v) }
            apply()
        }
        _accounts.value = _accounts.value + (platform to PlatformAccount(
            platform = platform,
            state = PlatformAccountState.LOGGED_IN,
            nickname = nickname,
            loginAtMs = now,
        ))
    }

    /**
     * 只更新昵称/附属标识，不动 cookie 与登录时间（探活回填）。
     * 调用方都是探活/带登录态请求成功后才调，所以一并清落盘的
     * expired 标志：只改内存态不清标志，进程重启又读回 EXPIRED，
     * 自愈路径是坏的（进设置页看一眼好了、重启又过期）。
     */
    fun updateProfile(
        platform: MusicPlatform,
        nickname: String?,
        extras: Map<String, String> = emptyMap(),
    ) {
        if (cookie(platform) == null) return
        prefs?.edit()?.apply {
            if (nickname != null) putString(key(platform, "nickname"), nickname)
            putBoolean(key(platform, "expired"), false)
            extras.forEach { (k, v) -> putString(key(platform, "x.$k"), v) }
            apply()
        }
        val current = account(platform)
        _accounts.value = _accounts.value + (platform to current.copy(
            state = PlatformAccountState.LOGGED_IN,
            nickname = nickname ?: current.nickname,
        ))
    }

    fun markExpired(platform: MusicPlatform) {
        if (cookie(platform) == null) return
        prefs?.edit()?.putBoolean(key(platform, "expired"), true)?.apply()
        _accounts.value = _accounts.value + (platform to
            account(platform).copy(state = PlatformAccountState.EXPIRED))
    }

    fun clear(platform: MusicPlatform) {
        prefs?.edit()?.apply {
            // 用途开关是用户偏好不是凭据，退出登录保留（重登不用重设）
            prefs.all.keys
                .filter {
                    it.startsWith("${platform.apiValue}.") &&
                        !it.startsWith("${platform.apiValue}.use.")
                }
                .forEach { remove(it) }
            apply()
        }
        _accounts.value = _accounts.value + (platform to PlatformAccount(platform))
    }

    /**
     * 白名单注入判定：https + host 命中某平台自有域名后缀 + 该平台已登录
     * （过期态不发，免得拿死 cookie 触发风控）才返回 Cookie 头值。
     */
    fun cookieHeaderFor(
        host: String,
        scheme: String,
        purpose: CredentialPurpose,
    ): String? {
        if (!scheme.equals("https", ignoreCase = true)) return null
        val normalized = host.lowercase()
        for ((platform, suffixes) in COOKIE_HOST_SUFFIXES) {
            if (suffixes.none { normalized == it || normalized.endsWith(".$it") }) continue
            if (account(platform).state != PlatformAccountState.LOGGED_IN) return null
            return cookieForPurpose(platform, purpose)
        }
        return null
    }

    private fun loadAll(): Map<MusicPlatform, PlatformAccount> =
        MusicPlatform.entries.associateWith { platform ->
            val cookie = prefs?.getString(key(platform, "cookie"), null)
            when {
                cookie.isNullOrBlank() -> PlatformAccount(platform)
                prefs.getBoolean(key(platform, "expired"), false) -> PlatformAccount(
                    platform = platform,
                    state = PlatformAccountState.EXPIRED,
                    nickname = prefs.getString(key(platform, "nickname"), null),
                    loginAtMs = prefs.getLong(key(platform, "loginAt"), 0L),
                )
                else -> PlatformAccount(
                    platform = platform,
                    state = PlatformAccountState.LOGGED_IN,
                    nickname = prefs.getString(key(platform, "nickname"), null),
                    loginAtMs = prefs.getLong(key(platform, "loginAt"), 0L),
                )
            }
        }

    private fun openPrefs(): SharedPreferences? {
        fun create(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
        return runCatching { create() }.getOrElse {
            // Keystore 损坏/备份恢复后密钥对不上时，删掉重建（登录态丢了重登，
            // 好过整个账号功能在启动时崩掉）
            runCatching { context.deleteSharedPreferences(PREFS_NAME) }
            runCatching { create() }.getOrNull()
        }
    }

    private fun key(platform: MusicPlatform, field: String) = "${platform.apiValue}.$field"

    companion object {
        private const val PREFS_NAME = "platform_accounts"

        /**
         * cookie 可发往的域名后缀（平台自有域名）。
         * 注意不含解析网关与任何 CDN；QQ 的 musickey 走 musicu 请求体，
         * 这里的 cookie 头只是给 y.qq.com 系接口的补充。
         */
        val COOKIE_HOST_SUFFIXES: Map<MusicPlatform, List<String>> = mapOf(
            MusicPlatform.NETEASE to listOf("music.163.com"),
            MusicPlatform.QQ to listOf("y.qq.com"),
            MusicPlatform.KUGOU to listOf("kugou.com"),
            MusicPlatform.KUWO to listOf("kuwo.cn"),
            MusicPlatform.JOOX to listOf("joox.com"),
            MusicPlatform.QISHUI to listOf("qishui.com"),
            MusicPlatform.BILIBILI to listOf("bilibili.com"),
        )

        /** 各平台登录关键 cookie（任一存在即视为已登录） */
        val LOGIN_COOKIE_NAMES: Map<MusicPlatform, List<String>> = mapOf(
            MusicPlatform.NETEASE to listOf("MUSIC_U"),
            MusicPlatform.QQ to listOf("qm_keyst", "qqmusic_key"),
            MusicPlatform.KUGOU to listOf("KuGoo", "token"),
            MusicPlatform.KUWO to listOf("userid"),
            MusicPlatform.JOOX to listOf("session_key", "wmid"),
            // 汽水确认后下发的可能是 sessionid_ss 一组（同源 passport 实测形态），
            // 只认 sessionid 会把已登录误判成没拿到 cookie
            MusicPlatform.QISHUI to listOf("sessionid", "sessionid_ss", "sid_tt", "sid_guard"),
            MusicPlatform.BILIBILI to listOf("SESSDATA"),
        )

        fun hasLoginCookie(platform: MusicPlatform, cookieHeader: String): Boolean {
            val names = LOGIN_COOKIE_NAMES[platform] ?: return false
            val parsed = CookieHeaders.parse(cookieHeader)
            return names.any { !parsed[it].isNullOrEmpty() }
        }
    }
}
