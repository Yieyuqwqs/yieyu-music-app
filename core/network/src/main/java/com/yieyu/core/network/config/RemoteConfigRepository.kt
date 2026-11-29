package com.yieyu.core.network.config

import android.content.Context
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.source.SourceProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 远程配置 = 本项目的「热更新」。
 *
 * 说明清楚这个能力的边界：**只热更配置，不热更代码**。
 * - 能改：解析服务地址 / 密钥（可选）/ 客户端搜索开关 / 公告 / 最低音质
 * - 不能改：任何逻辑、资源、布局 —— 那需要 Tinker 类方案，风险和成本都不是这个项目该背的
 *
 * 数据来自仓库里的 `remote/config.json`（或 `REMOTE_CONFIG_URL` 指定的地址），
 * 拉到后校验、落盘、下次启动直接用；拉不到就用上次成功的，再不行就用内置默认值。
 */
@Serializable
data class RemoteConfig(
    val version: Int = 0,
    /** 覆盖「设置页」里的解析服务地址（null/空 = 不覆盖） */
    val baseUrl: String? = null,
    /** 覆盖 API Key（一般别放，除非要给所有人统一发 key） */
    val apiKey: String? = null,
    /** 客户端搜索总开关（紧急关闭用） */
    val searchEnabled: Boolean = true,
    /** 公告，显示在设置页 */
    val note: String? = null,
    /** 最低允许音质（例如 "128k"），空 = 不限制 */
    val minQuality: String? = null,
) {
    companion object {
        val EMPTY = RemoteConfig()
    }
}

@Singleton
class RemoteConfigRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val client: OkHttpClient,
    private val json: Json,
) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _config = MutableStateFlow(read())
    val config: StateFlow<RemoteConfig> = _config.asStateFlow()

    /** 上次成功拉取的时间（0 = 从没成功过） */
    val lastCheckedAt: Long get() = prefs.getLong(KEY_CHECKED_AT, 0L)

    val url: String get() = BuildConfig.REMOTE_CONFIG_URL

    /** 解析服务地址覆盖值；没有就返回 null，由调用方回落到设置页 */
    fun baseUrlOverride(): String? =
        _config.value.baseUrl?.let { SourceProtocol.normalizeBase(it) }?.takeIf { it.isNotBlank() }

    /** API Key 覆盖值 */
    fun apiKeyOverride(): String? = _config.value.apiKey?.takeIf { it.isNotBlank() }

    fun searchEnabled(): Boolean = _config.value.searchEnabled

    /** 启动时后台拉一次，失败静默（不影响使用） */
    fun refreshAsync() {
        scope.launch { runCatching { refresh() } }
    }

    /** 手动刷新：设置页「检查更新」 */
    suspend fun refresh(): Result<RemoteConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val text = fetch()
            val parsed = json.decodeFromString(RemoteConfig.serializer(), text)
            validate(parsed)
            prefs.edit()
                .putString(KEY_CONFIG, text)
                .putLong(KEY_CHECKED_AT, System.currentTimeMillis())
                .apply()
            _config.value = parsed
            parsed
        }
    }

    private fun read(): RemoteConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return RemoteConfig.EMPTY
        return runCatching { json.decodeFromString(RemoteConfig.serializer(), raw) }
            .getOrDefault(RemoteConfig.EMPTY)
    }

    private fun fetch(): String {
        val target = SourceProtocol.normalizeBase(url)
        require(target.startsWith("https://", true) || target.startsWith("http://", true)) {
            "远程配置地址必须是 http(s)：$url"
        }
        val request = Request.Builder()
            .url(target)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body?.string().orEmpty()
                // 防御：远程配置不该是个大文件
                if (body.length > MAX_BYTES) throw IOException("配置过大：${body.length} 字节")
                if (body.isBlank()) throw IOException("配置为空")
                return body
            }
        } catch (e: IOException) {
            throw e
        }
    }

    /** 只接受已知字段的合法取值；不合法就整份拒绝（宁可不用，也不能用错的地址播不出歌） */
    private fun validate(config: RemoteConfig) {
        config.baseUrl?.let { raw ->
            if (raw.isNotBlank()) {
                val normalized = SourceProtocol.normalizeBase(raw)
                require(normalized.startsWith("http://", true) || normalized.startsWith("https://", true)) {
                    "baseUrl 非法：$raw"
                }
            }
        }
        config.minQuality?.let { q ->
            require(q in QUALITY_WORDS) { "minQuality 不认识：$q" }
        }
    }

    private companion object {
        const val PREFS = "remote_config"
        const val KEY_CONFIG = "config_json"
        const val KEY_CHECKED_AT = "checked_at"
        const val MAX_BYTES = 64 * 1024
        val QUALITY_WORDS = setOf("128k", "320k", "flac", "flac24bit", "master")
    }
}
