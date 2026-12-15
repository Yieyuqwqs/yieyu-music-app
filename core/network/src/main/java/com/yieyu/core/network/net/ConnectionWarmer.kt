package com.yieyu.core.network.net

import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.source.SourceProtocol
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** 连接预热的纯决策逻辑（单测守口径，[ConnectionWarmer] 只执行）。 */
object WarmupPolicy {

    /** 两次预热最小间隔：连接池保活 5 分钟，60 秒内重复预热纯属浪费 */
    const val MIN_INTERVAL_MS = 60_000L

    /** 一次预热最多碰几个 host（网关 + 主要平台，见 ConnectionWarmer） */
    const val MAX_HOSTS = 7

    fun shouldWarm(lastWarmMs: Long, nowMs: Long): Boolean =
        lastWarmMs <= 0L || nowMs - lastWarmMs >= MIN_INTERVAL_MS

    /** 本次要预热的 https host 列表：用户配置的解析网关排第一（点歌解析最先打它），平台域名随后；去重、
     * 封顶。 */
    fun hostsToWarm(gatewayBaseUrl: String?, platformHosts: List<String>): List<String> {
        val gatewayHost = gatewayBaseUrl
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?.let { runCatching { URI(it).host }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        return (listOfNotNull(gatewayHost) + platformHosts)
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_HOSTS)
    }
}

/** DNS/TCP/TLS 预连接：App 启动（首帧后空闲）时对解析网关与主要平台 API 域名各发一个无头 HEAD，
 * 把连接提前建好放进全 App 共用的 OkHttp 连接池。 */
@Singleton
class ConnectionWarmer @Inject constructor(
    client: OkHttpClient,
    private val settings: RemoteApiSettings,
    private val remoteConfig: RemoteConfigRepository,
) {

    /** 派生 client：共享连接池与调度器，拦截器全摘（见类注释） */
    private val warmClient: OkHttpClient = client.newBuilder()
        .apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val lastWarmMs = AtomicLong(0L)

    /** 触发一轮预热（节流内直接返回）。可在任意线程调用。 */
    fun warmUp(nowMs: Long = System.currentTimeMillis()) {
        val last = lastWarmMs.get()
        WarmupPolicy.shouldWarm(last, nowMs).takeIf { it } ?: return
        lastWarmMs.compareAndSet(last, nowMs).takeIf { it } ?: return
        val hosts = WarmupPolicy.hostsToWarm(
            // 预热实际生效的网关（用户自定义 > 远程覆盖 > 默认，与 ResolveClient 同口径）
            gatewayBaseUrl = runCatching {
                SourceProtocol.effectiveBaseUrl(
                    userBaseUrl = settings.baseUrl(),
                    userCustomized = settings.isCustomized(),
                    remoteOverride = remoteConfig.baseUrlOverride(),
                )
            }.getOrNull(),
            platformHosts = PLATFORM_HOSTS,
        )
        for (host in hosts) {
            val request = Request.Builder()
                .url("https://$host/")
                .head()
                .header("User-Agent", HttpDefaults.USER_AGENT)
                .build()
            runCatching {
                warmClient.newCall(request).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        // 预热失败静默：真请求时会自己建连
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // 关掉即归还连接池；状态码不关心
                        response.close()
                    }
                })
            }
        }
    }

    private companion object {
        /** 主要平台 API 域名（与各 SearchProvider / DirectPlayResolver 实际打
         * 的 host 对齐；只预热搜索/解析入口，CDN 域名随歌曲变化无法预知，靠播放流连接池复用）。 */
        // host 运行时从敏感串生成器取，不在 dex 里留明文域名
        val PLATFORM_HOSTS: List<String> get() = listOf(
            SensitiveStrings.neteaseOrigin,
            SensitiveStrings.cYQqLyricFcgiQueryLyricNew,
            SensitiveStrings.kuwoOrigin,
            SensitiveStrings.gatewayKugou,
            SensitiveStrings.bilibiliPlayerPagelist,
            SensitiveStrings.uYQqMusicu,
        ).map { it.substringAfter("://").substringBefore("/") }
    }
}
