package com.yieyu.core.player.audio

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.IOException
import java.util.concurrent.Executors
import okhttp3.OkHttpClient

/**
 * 请求头口径（纯逻辑，单测守）：直链自带的显式 User-Agent 优先，
 * 默认 UA 只在直链没带时兜底。
 *
 * 为什么：部分 CDN 按解析时用的 UA 签名/放行（哔哩、酷狗等），
 * 解析层把那个 UA 随 headers 带下来就是要原样发出去；此前
 * setUserAgent(默认) 与 setDefaultRequestProperties(headers)
 * 并存，谁覆盖谁取决于 Media3 内部拼头顺序，显式 UA 可能被
 * 默认 UA 顶掉 → CDN 403。这里先把显式 UA 摘出来当唯一 UA，
 * 其余头原样保留，拼头顺序不再影响结果。
 */
internal object RequestHeaderPolicy {

    data class Resolved(val userAgent: String, val properties: Map<String, String>)

    fun resolve(headers: Map<String, String>, fallbackUserAgent: String): Resolved {
        // 头名大小写不敏感；多个 UA 时取第一个非空，其余一律摘掉防重复头
        val explicit = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) && it.value.isNotBlank() }
            ?.value
        val properties = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        return Resolved(explicit ?: fallbackUserAgent, properties)
    }
}

/**
 * 旧版拉流口径（ad58da5 起、真机能播的那套，单测钉住防再漂移）：
 * DefaultHttpDataSource（HttpURLConnection）+ 跨协议重定向跟随 +
 * 连接 20 秒 / 读 25 秒。2026-12-12 秒播批把主播放器换成
 * OkHttpDataSource 并关掉跨协议重定向（followSslRedirects=false）、
 * 超时压到 10/20 秒后真机放不了歌——CDN 把 https 直链 302 到
 * http 节点时 OkHttp 直接把 302 当错误回给 ExoPlayer。恢复旧口径：
 * 重定向由 HttpURLConnection 跟随（含 https→http），http 首链
 * 也直接播；「允许明文 http」开关只管网关接口请求，不堵拉流。
 */
internal object LegacyStreamingPolicy {
    const val ALLOW_CROSS_PROTOCOL_REDIRECTS = true
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 25_000
}

/**
 * 直链请求头登记表（拉流层自带的一份，单测守）：
 * - 新登记为空时保留旧头：同一 URL 重解析后解析层可能登记空头
 *   （UrlResolver.put 空头会删登记），但 CDN 防盗链要的
 *   Referer/UA 并没有变，空登记把旧头冲掉就会 403。非空新头
 *   正常覆盖旧头。
 * - 容量 [DEFAULT_CAPACITY]=128 抵消主+备双写：UrlResolver 缓存
 *   64 首、headers 按主链+备用链双写登记（容量 64×2），本表同
 *   口径，备用条目不把主链条目挤出去。LRU 淘汰最久未用。
 */
internal class HeaderRegistry(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val headersByUrl =
        object : LinkedHashMap<String, Map<String, String>>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Map<String, String>>?,
            ): Boolean = size > capacity
        }

    /** 登记并返回实际要发的头：[fresh] 非空覆盖旧头，为空保留旧头 */
    @Synchronized
    fun effective(url: String, fresh: Map<String, String>): Map<String, String> {
        if (fresh.isNotEmpty()) {
            // 拷贝一份：调用方的 map 之后被改不能串到已登记的头
            headersByUrl[url] = LinkedHashMap(fresh)
            return headersByUrl[url].orEmpty()
        }
        return headersByUrl[url].orEmpty()
    }

    @Synchronized
    fun size(): Int = headersByUrl.size

    companion object {
        const val DEFAULT_CAPACITY = 128
    }
}

/**
 * 网络字节计量聚合（纯逻辑，单测守）：read 每块都回调会让
 * Loader 线程每块都进计量落盘（同步锁+持久化节流判断）。
 * 这里先攒到 [FLUSH_THRESHOLD_BYTES] 再交出去一次，close/重开
 * 时 flush 余量；实际回调由调用方移到后台线程执行
 * （见 HeaderAwareDataSources 的计量执行器），Loader 线程
 * 只做一次加法和比较。
 */
internal class NetworkBytesAggregator(
    private val thresholdBytes: Long = FLUSH_THRESHOLD_BYTES,
) {
    private var pendingBytes: Long = 0L

    /** 累加一块；攒够阈值返回要上报的字节数，否则 null */
    @Synchronized
    fun add(bytes: Long): Long? {
        if (bytes <= 0L) return null
        pendingBytes += bytes
        if (pendingBytes < thresholdBytes) return null
        val flush = pendingBytes
        pendingBytes = 0L
        return flush
    }

    /** 取出余量上报（close/重开时）；没有余量返回 null */
    @Synchronized
    fun flush(): Long? {
        if (pendingBytes <= 0L) return null
        val flush = pendingBytes
        pendingBytes = 0L
        return flush
    }

    companion object {
        /** 256KB 一报：320k 约 6 秒、FLAC 约 2 秒一次，归因仍在同一首歌内 */
        const val FLUSH_THRESHOLD_BYTES = 256L * 1024
    }
}

/**
 * 按 URL 注入请求头（User-Agent / Referer / Cookie 等），用于防止直链 403。
 * ExoPlayer 每次 open 前都会走这里，所以解析出直链后再登记头也能生效。
 *
 * 主备直链切换全关（旧版口径）：ad58da5 能播的那版根本没有备用
 * 链切换，主链 open 失败/read 中途断流都原样上抛、由播放器
 * 自愈链重解析。备用切换是秒播批（1f4cb0a）加的，中途按已读
 * 偏移切备用链续读更假设主备同流同字节序，CDN 内容/分片不一致
 * 时会把解码器喂坏。按「选更旧版者」全关：[backupUrlFor] 参数
 * 只为兼容现有调用方签名保留，传入也不使用。
 */
internal class HeaderInjectingDataSource(
    private val factoryFor: (Map<String, String>) -> DataSource,
    private val headersFor: (Uri) -> Map<String, String>,
    /**
     * 网络字节计量回调（流量报告）：只计 http/https 读到的字节，
     * 本地文件不计。回调先聚合（见 [NetworkBytesAggregator]），
     * 再经 [meteringDispatcher] 移到后台线程执行——绝不在
     * Loader 线程直接落盘。归因按上报时刻的播放状态，聚合窗口
     * 内切歌可能串一小段到下一首，流量报告可接受。
     */
    private val onNetworkBytes: ((Long) -> Unit)? = null,
    /** 已全关（见类注释）：只保留签名兼容，传入不使用 */
    @Suppress("UNUSED_PARAMETER")
    backupUrlFor: ((Uri) -> String?)? = null,
    /** 请求头登记表；生产路径传共享实例，跨 DataSource 实例保留旧头 */
    private val headerRegistry: HeaderRegistry = HeaderRegistry(),
    /** 计量回调的执行方式；默认移到后台单线程，单测可注入同步执行 */
    private val meteringDispatcher: ((Long) -> Unit, Long) -> Unit =
        { callback, bytes -> HeaderAwareDataSources.dispatchMetering(callback, bytes) },
) : DataSource {

    private var delegate: DataSource? = null

    /** 当前 delegate 是否走网络（本地文件读字节不算流量） */
    @Volatile
    private var delegateIsNetwork: Boolean = false

    /** 本地文件（content/file 等非 http scheme）的委托工厂；null 时只支持 http */
    var localFactory: DataSource.Factory? = null
    private val listeners = mutableListOf<TransferListener>()

    private val metering = NetworkBytesAggregator()

    override fun addTransferListener(transferListener: TransferListener) {
        // 同一监听重复注册只登记一次：旧写法每次都转发给 delegate，
        // DefaultHttpDataSource 内部列表重复累积，带宽统计被重复回调
        // （桥接重复注册）；新 delegate 在 openDelegate 里统一补登记。
        if (transferListener in listeners) return
        listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        // 二次 open 先关旧 delegate 并上报上一段计量余量，
        // 否则连接泄漏、余量还会串到下一首的归因里
        flushMetering()
        runCatching { delegate?.close() }
        delegate = null
        val scheme = dataSpec.uri.scheme?.lowercase()
        delegateIsNetwork = scheme == "http" || scheme == "https"
        // 主链失败原样上抛（无备用切换，旧版口径），进播放器自愈链
        return openDelegate(dataSpec)
    }

    private fun openDelegate(dataSpec: DataSpec): Long {
        // 拉流不查明文（旧版口径）：http/https 直链都直接播，
        // 「允许明文 http」开关只管网关接口请求，不许堵已取到的链；
        // 本地 http 本就自动放行，这里更不设卡。
        val created = if (delegateIsNetwork || localFactory == null) {
            // 新登记为空保留旧头（见 HeaderRegistry）
            val headers = headerRegistry.effective(
                dataSpec.uri.toString(),
                headersFor(dataSpec.uri),
            )
            factoryFor(headers)
        } else {
            // 本地音乐 SAF content Uri / file 路径：走系统数据源，不注入请求头
            localFactory!!.createDataSource()
        }
        listeners.forEach { created.addTransferListener(it) }
        delegate = created
        return try {
            created.open(dataSpec)
        } catch (e: Exception) {
            runCatching { created.close() }
            if (delegate === created) delegate = null
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val current = delegate ?: throw IOException("DataSource 未 open")
        // 中途断流原样上抛，不切备用链续读（旧版口径，见类注释）
        val read = current.read(buffer, offset, length)
        if (read > 0 && delegateIsNetwork) {
            // 只聚合不落盘：攒够阈值才经 dispatcher 移线程上报；
            // 计量失败绝不打断播放
            metering.add(read.toLong())?.let { bytes ->
                runCatching { onNetworkBytes?.let { meteringDispatcher(it, bytes) } }
            }
        }
        return read
    }

    private fun flushMetering() {
        metering.flush()?.let { bytes ->
            runCatching { onNetworkBytes?.let { meteringDispatcher(it, bytes) } }
        }
    }

    override fun close() {
        flushMetering()
        runCatching { delegate?.close() }
        delegate = null
    }

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()
}

object HeaderAwareDataSources {

    private val DEFAULT_USER_AGENT: String = com.yieyu.core.domain.util.HttpDefaults.USER_AGENT

    /** 共享请求头登记表：DataSource 实例随媒体源重建，旧头要跨实例保留 */
    private val sharedHeaderRegistry = HeaderRegistry()

    /**
     * 计量回调专用后台单线程：流量落盘（同步锁/持久化）不在
     * Loader 线程做。单线程保证上报顺序；daemon 不挡进程退出，
     * 退出时未上报的余量最多丢一个聚合窗口，流量报告可接受。
     */
    private val meteringExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yieyu-metering").apply { isDaemon = true }
    }

    internal fun dispatchMetering(callback: (Long) -> Unit, bytes: Long) {
        runCatching {
            meteringExecutor.execute { runCatching { callback(bytes) } }
        }
    }

    /**
     * 拉流默认走旧版口径 DefaultHttpDataSource（见
     * [LegacyStreamingPolicy]：跨协议重定向跟随、20/25 秒超时），
     * 三处播放器都不传 [okHttpClient]。该参数只保留给单测/将来
     * 显式选择 OkHttp 的调用方；真要传，必须传摘掉网关明文守卫
     * 与计量/凭据拦截器的派生 client——明文开关只管网关接口，
     * 拉流不查（本地 http 自动放行、公网 http 直链直接播），
     * 跨协议重定向口径由那个 client 自己决定。生产路径不用它。
     *
     * [backupUrlFor] 已全关（旧版无备用切换，见
     * [HeaderInjectingDataSource] 类注释），只保留签名兼容。
     * [onNetworkBytes] 经聚合+后台线程上报，不在 Loader 线程落盘。
     */
    fun create(
        context: Context? = null,
        headersFor: (Uri) -> Map<String, String>,
        userAgent: String? = null,
        onNetworkBytes: ((Long) -> Unit)? = null,
        okHttpClient: OkHttpClient? = null,
        backupUrlFor: ((Uri) -> String?)? = null,
    ): DataSource.Factory = DataSource.Factory {
        HeaderInjectingDataSource(
            onNetworkBytes = onNetworkBytes,
            backupUrlFor = backupUrlFor,
            headerRegistry = sharedHeaderRegistry,
            factoryFor = { headers ->
                // 显式 UA 优先：headers 里的 User-Agent 不被默认 UA 覆盖
                val fallback = userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
                val resolved = RequestHeaderPolicy.resolve(headers, fallback)
                if (okHttpClient != null) {
                    // Factory 每次 open 新建、client 全局共享：请求头按 URL 现注入，
                    // 连接池/DNS/TLS 会话都在 client 里复用，不随 Factory 重建丢失。
                    OkHttpDataSource.Factory(okHttpClient)
                        .setUserAgent(resolved.userAgent)
                        .setDefaultRequestProperties(resolved.properties)
                        .createDataSource()
                } else {
                    // 旧版拉流：DefaultHttpDataSource + 跨协议重定向跟随
                    // + 20/25 秒超时（见 LegacyStreamingPolicy）。
                    // 网关直链不带 Cookie 等敏感头；直连/自定义源的
                    // Referer/UA 随重定向走与旧版一致。
                    DefaultHttpDataSource.Factory()
                        .setUserAgent(resolved.userAgent)
                        .setDefaultRequestProperties(resolved.properties)
                        .setAllowCrossProtocolRedirects(
                            LegacyStreamingPolicy.ALLOW_CROSS_PROTOCOL_REDIRECTS,
                        )
                        .setConnectTimeoutMs(LegacyStreamingPolicy.CONNECT_TIMEOUT_MS)
                        .setReadTimeoutMs(LegacyStreamingPolicy.READ_TIMEOUT_MS)
                        .createDataSource()
                }
            },
            headersFor = headersFor,
        ).apply {
            if (context != null) {
                localFactory = DefaultDataSource.Factory(context)
            }
        }
    }
}
