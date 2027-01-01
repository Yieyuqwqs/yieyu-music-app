package com.yieyu.core.network.config

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.ExternalStrings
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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/** 远程配置 = 本项目的「热更新」。说明清楚这个能力的边界：只热更配置，不热更代码。 */
@Serializable
data class RemoteConfig(
    val version: Int = 0,
    /** 覆盖「设置页」里的解析服务地址（null/空 = 不覆盖） */
    val baseUrl: String? = null,
    /** 覆盖 API Key（一般别放，除非要给所有人统一发 key） */
    val apiKey: String? = null,
    /** 客户端搜索总开关（紧急关闭用） */
    val searchEnabled: Boolean = true,
    /** 按平台关搜索：填平台 apiValue（netease/qq/kugou/kuwo/bilibili…）。某
     * 个平台接口整体挂了时只关它，不用把所有平台的搜索一起关掉。 */
    val disabledSearchPlatforms: List<String>? = null,
    /** 公告，显示在设置页 */
    val note: String? = null,
    /** 最低允许音质（例如 "128k"），空 = 不限制 */
    val minQuality: String? = null,
    /** 发布者对 [RemoteConfigSignature.canonical] 的 ECDSA 签名（Base64），无签名不接受 */
    val signature: String? = null,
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

    val url: String get() = ExternalStrings.remoteConfigUrl

    /** 解析服务地址覆盖值；没有就返回 null，由调用方回落到设置页 */
    fun baseUrlOverride(): String? =
        _config.value.baseUrl?.let { SourceProtocol.normalizeBase(it) }?.takeIf { it.isNotBlank() }

    /** API Key 覆盖值 */
    fun apiKeyOverride(): String? = _config.value.apiKey?.takeIf { it.isNotBlank() }

    fun searchEnabled(): Boolean = _config.value.searchEnabled

    /** 某个平台的客户端搜索是否开着：总开关关则全关，否则看平台黑名单 */
    fun searchEnabled(platform: com.yieyu.core.domain.repository.MusicPlatform): Boolean {
        val config = _config.value
        return config.searchEnabled &&
            config.disabledSearchPlatforms.orEmpty()
                .none { it.equals(platform.apiValue, ignoreCase = true) }
    }

    /** 最低允许音质（远程配置）；null = 不限制。解析降档不许降到它以下 */
    fun minQuality(): AudioQuality? = SourceProtocol.minQualityOf(_config.value.minQuality)

    private val refreshMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var refreshJob: kotlinx.coroutines.Job? = null

    /** 启动时后台拉一次，失败静默（不影响使用）；重复调用不叠加请求 */
    fun refreshAsync() {
        refreshJob?.takeIf { it.isActive }?.let { return }
        refreshJob = scope.launch {
            try {
                refresh()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 后台刷新失败静默：继续用上次成功的配置
            }
        }
    }

    /** 手动刷新：设置页「检查更新」 */
    suspend fun refresh(): Result<RemoteConfig> = refreshMutex.withLock {
        withContext(Dispatchers.IO) {
            val result = runCatching {
                val text = fetch()
                val parsed = sanitize(json.decodeFromString(RemoteConfig.serializer(), text))
                validate(parsed)
                require(RemoteConfigSignature.verify(parsed)) { "远程配置签名校验失败，拒绝" }
                // 版本只进不退：旧配置被重放（CDN 缓存/中间人）不能把新地址盖回去
                val current = _config.value
                require(current.version <= 0 || parsed.version >= current.version) {
                    "远程配置版本回退：${parsed.version} < ${current.version}，拒绝"
                }
                prefs.edit()
                    // 落盘的是清洗后的版本，不是原文：原文里多余的空白/超长公告不进存储
                    .putString(KEY_CONFIG, json.encodeToString(RemoteConfig.serializer(), parsed))
                    .putLong(KEY_CHECKED_AT, System.currentTimeMillis())
                    .apply()
                _config.value = parsed
                parsed
            }
            // runCatching 会把取消也包成 failure，必须原样抛出
            (result.exceptionOrNull()
                as? kotlinx.coroutines.CancellationException)
                ?.let { throw it }
            result
        }
    }

    private fun read(): RemoteConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return RemoteConfig.EMPTY
        // 落盘的配置读回来也要过同一套校验：旧版本/手改过的 prefs 不能绕过 validate
        return runCatching {
            sanitize(json.decodeFromString(RemoteConfig.serializer(), raw)).also {
                validate(it)
                require(it.version <= 0 || RemoteConfigSignature.verify(it)) { "落盘配置签名失效" }
            }
        }.getOrDefault(RemoteConfig.EMPTY)
    }

    /** 字段级清洗：trim、空白归 null、公告限长、minQuality 归一小写 */
    private fun sanitize(config: RemoteConfig): RemoteConfig = config.copy(
        baseUrl = config.baseUrl?.trim()?.takeIf { it.isNotEmpty() },
        apiKey = config.apiKey?.trim()?.takeIf { it.isNotEmpty() },
        note = config.note?.trim()?.take(MAX_NOTE_LENGTH)?.takeIf { it.isNotEmpty() },
        minQuality = config.minQuality?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        signature = config.signature?.trim()?.takeIf { it.isNotEmpty() },
        disabledSearchPlatforms = config.disabledSearchPlatforms
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() },
    )

    private fun fetch(): String {
        // 配置地址本身带路径（.../remote/config.json），不能走 normalizeBase 削路径，
        // 只做 scheme 检查：远程配置能改解析地址和密钥。
        val target = url.trim()
        val uri = runCatching { java.net.URI(target) }.getOrNull()
        val host = uri?.host.orEmpty()
        require(
            uri != null && host.isNotBlank() &&
                (uri.scheme.equals("https", true) ||
                    (uri.scheme.equals("http", true) && SourceProtocol.isPrivateHost(host))),
        ) { "远程配置地址必须是 https（内网调试可用 http）：$url" }
        val request = Request.Builder()
            .url(target)
            .header("Accept", HttpDefaults.MIME_APPLICATION_JSON)
            .header("Cache-Control", "no-cache")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                response.isSuccessful.takeIf { it }
                    ?: throw IOException("HTTP ${response.code}")
                // 边读边限长：先 string() 全读进来再查长度，防御就晚了
                val source = response.body?.source() ?: throw IOException("配置为空")
                val buffer = okio.Buffer()
                var total = 0L
                generateSequence { source.read(buffer, READ_CHUNK) }
                    .takeWhile { it != -1L }
                    .forEach { read ->
                        total += read
                        total.takeIf { it > MAX_BYTES }?.let {
                            throw IOException("配置过大（超过 ${MAX_BYTES / 1024}KB）")
                        }
                    }
                return buffer.readUtf8().takeIf { it.isNotBlank() }
                    ?: throw IOException("配置为空")
            }
        } catch (e: IOException) {
            throw e
        }
    }

    /** 只接受已知字段的合法取值；不合法就整份拒绝（宁可不用，也不能用错的地址播不出歌） */
    private fun validate(config: RemoteConfig) {
        require(config.version >= 0) { "version 非法：${config.version}" }
        config.baseUrl?.let { raw ->
            val normalized = SourceProtocol.normalizeBase(raw)
            require(normalized.isNotBlank()) { "baseUrl 非法：$raw" }
            // 远程配置指定的解析地址默认必须 https：它能决定密钥发到哪台主机，
            // 明文地址等于让中间人收走凭据。内网自建网关（私有地址）放行。
            val host = normalized.substringAfter("://").substringBefore('/').substringBefore(':')
            require(normalized.startsWith("https://", true) || SourceProtocol.isPrivateHost(host)) {
                "baseUrl 必须是 https（内网地址除外）：$raw"
            }
        }
        config.apiKey?.let { key ->
            require(key.length <= MAX_KEY_LENGTH && key.none { it.isWhitespace() || it.isISOControl() }) {
                "apiKey 非法（过长或含空白/控制字符）"
            }
        }
        config.minQuality?.let { q ->
            require(q in QUALITY_WORDS) { "minQuality 不认识：$q" }
        }
        config.disabledSearchPlatforms?.forEach { value ->
            require(
                com.yieyu.core.domain.repository.MusicPlatform.entries
                    .any { it.apiValue == value },
            ) { "disabledSearchPlatforms 里有不认识的平台：$value" }
        }
    }

    private companion object {
        const val PREFS = "remote_config"
        const val KEY_CONFIG = "config_json"
        const val KEY_CHECKED_AT = "checked_at"
        const val MAX_BYTES = 64 * 1024
        const val READ_CHUNK = 8L * 1024
        const val MAX_NOTE_LENGTH = 500
        const val MAX_KEY_LENGTH = 512
        val QUALITY_WORDS = setOf("128k", "320k", "flac", "flac24bit", "master")
    }
}
