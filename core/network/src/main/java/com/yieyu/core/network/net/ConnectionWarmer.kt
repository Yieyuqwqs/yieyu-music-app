package com.yieyu.core.network.net

import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.HttpDefaults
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

/**
 * 连接预热的纯决策逻辑（单测守口径，[ConnectionWarmer] 只执行）。
 */
object WarmupPolicy {

    /** 两次预热最小间隔：连接池保活 5 分钟，60 秒内重复预热纯属浪费 */
    const val MIN_INTERVAL_MS = 60_000L

    /** 一次预热最多碰几个 host（网关 + 主要平台，见 ConnectionWarmer） */
    const val MAX_HOSTS = 7

    fun shouldWarm(lastWarmMs: Long, nowMs: Long): Boolean =
        lastWarmMs <= 0L || nowMs - lastWarmMs >= MIN_INTERVAL_MS

    /**
     * 本次要预热的 https host 列表：用户配置的解析网关排第一
     * （点歌解析最先打它），平台域名随后；去重、封顶。
     * 只收 https——明文网关不预热（不为省几百毫秒把请求发到
     * 明文通道上；真点歌时该走的路径照常走）。
     * 解析不出 host 的地址直接丢弃，绝不猜。
     */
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

/**
 * DNS/TCP/TLS 预连接：App 启动（首帧后空闲）时对解析网关与主要
 * 平台 API 域名各发一个无头 HEAD，把连接提前建好放进全 App
 * 共用的 OkHttp 连接池。用户搜完歌点下去时，解析请求直接复用
 * 热连接，省掉 DNS + TCP + TLS 握手（移动网络上约 100~400ms，
 * 是「点歌到出声」里除解析本身外最大的一块可消除延迟）。
 *
 * 隐私/安全口径：
 * - 请求不带 cookie、不带网关密钥、不带任何账号信息，只有 UA
 *   和 `HEAD /`；派生 client 摘掉全部拦截器，守卫/计量都不跑，
 *   预热流量不进流量报告（每 host 至多几百字节握手+响应头）。
 * - 只碰 https host（见 [WarmupPolicy.hostsToWarm]）。
 * - 响应状态码无所谓（404/403 也说明 TLS 已通、连接已入池），
 *   立刻关闭归还连接池；失败静默，预热只是优化。
 * - 节流 60 秒（[WarmupPolicy.shouldWarm]），且全程异步，
 *   不阻塞启动与 UI。
 */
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
        if (!WarmupPolicy.shouldWarm(last, nowMs)) return
        if (!lastWarmMs.compareAndSet(last, nowMs)) return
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
        /**
         * 主要平台 API 域名（与各 SearchProvider / DirectPlayResolver
         * 实际打的 host 对齐；只预热搜索/解析入口，CDN 域名随歌曲
         * 变化无法预知，靠播放流连接池复用）。网关 host 动态排第一，
         * 这里的顺序即预热优先级，封顶见 [WarmupPolicy.MAX_HOSTS]。
         */
        val PLATFORM_HOSTS = listOf(
            "music.163.com",
            "c.y.qq.com",
            "www.kuwo.cn",
            "gateway.kugou.com",
            "api.bilibili.com",
            "u.y.qq.com",
        )
    }
}
