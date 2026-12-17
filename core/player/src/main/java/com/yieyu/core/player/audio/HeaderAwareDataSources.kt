package com.yieyu.core.player.audio

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.yieyu.core.domain.util.AudioHeadSniff
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.util.RangeResponseValidator
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient

/** 请求头口径（纯逻辑，单测守）：直链自带的显式 User-Agent 优先，默认 UA 只在直链没带时兜底。 */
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

/** 旧版拉流口径（ad58da5 起、真机能播的那套，单测钉住防再漂移）：
 * DefaultHttpDataSource（HttpURLConnection）+ 跨协议重定向跟随 +连接 20 秒 / 读 25 秒。 */
internal object LegacyStreamingPolicy {
    const val ALLOW_CROSS_PROTOCOL_REDIRECTS = true
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 25_000
}

/** 直链请求头登记表（拉流层自带的一份，单测守）：新登记为空时保留旧头：
 * 同一 URL 重解析后解析层可能登记空头（UrlResolver.put 空头会删登记）。 */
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
        fresh.takeIf { it.isNotEmpty() }?.let {
            // 拷贝一份：调用方的 map 之后被改不能串到已登记的头
            headersByUrl[url] = LinkedHashMap(it)
        }
        return headersByUrl[url].orEmpty()
    }

    @Synchronized
    fun size(): Int = headersByUrl.size

    companion object {
        const val DEFAULT_CAPACITY = 128
    }
}

/** 拉流解密分流（纯逻辑，单测守）：ekey 在场不等于真加密，首块真实
 * 字节是真音频头就明文播，非音频才解密；已验结论按 URL 复用。 */
internal object StreamDecryptPolicy {

    enum class Decision { PLAIN, DECRYPT, UNDECIDED }

    fun decide(head: ByteArray, verifiedEncrypted: Boolean?): Decision = when {
        verifiedEncrypted == false -> Decision.PLAIN
        verifiedEncrypted == true -> Decision.DECRYPT
        head.size < 4 -> Decision.UNDECIDED
        AudioHeadSniff.sniffHead(head).isAudio -> Decision.PLAIN
        else -> Decision.DECRYPT
    }
}

/** URL → 是否真加密（首块验过才登记，跨 DataSource 实例复用） */
internal class StreamKindRegistry(
    private val capacity: Int = HeaderRegistry.DEFAULT_CAPACITY,
) {
    private val encryptedByUrl =
        object : LinkedHashMap<String, Boolean>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Boolean>?,
            ): Boolean = size > capacity
        }

    @Synchronized
    fun verified(url: String): Boolean? = encryptedByUrl[url]

    @Synchronized
    fun record(url: String, encrypted: Boolean) {
        encryptedByUrl[url] = encrypted
    }
}

/** 网络字节计量聚合（纯逻辑，单测守）：read 每块都回调会让 Loader 线程每块都进计量落盘（同步锁+持
 * 久化节流判断）。 */
internal class NetworkBytesAggregator(
    private val thresholdBytes: Long = FLUSH_THRESHOLD_BYTES,
) {
    private var pendingBytes: Long = 0L

    /** 累加一块；攒够阈值返回要上报的字节数，否则 null */
    @Synchronized
    fun add(bytes: Long): Long? {
        pendingBytes += bytes.takeIf { it > 0L } ?: return null
        return pendingBytes.takeIf { it >= thresholdBytes }
            ?.also { pendingBytes = 0L }
    }

    /** 取出余量上报（close/重开时）；没有余量返回 null */
    @Synchronized
    fun flush(): Long? =
        pendingBytes.takeIf { it > 0L }?.also { pendingBytes = 0L }

    companion object {
        /** 256KB 一报：320k 约 6 秒、FLAC 约 2 秒一次，归因仍在同一首歌内 */
        const val FLUSH_THRESHOLD_BYTES = 256L * 1024
    }
}

/** Range 响应异常计数（观测式校验的账本）：服务器作恶形态（206 起点错位、Range+gzip、
 * 忽略 Range）只计数，不拦截播放。计数是进程内累计，排障时看形态分布，不记 URL/头值。 */
internal object RangeAnomalyCounter {
    private val counts = ConcurrentHashMap<RangeResponseValidator.Anomaly, AtomicLong>()

    fun record(anomalies: Set<RangeResponseValidator.Anomaly>) {
        anomalies.forEach { anomaly ->
            counts.getOrPut(anomaly) { AtomicLong(0) }.incrementAndGet()
        }
    }

    fun count(anomaly: RangeResponseValidator.Anomaly): Long =
        counts[anomaly]?.get() ?: 0L

    fun snapshot(): Map<RangeResponseValidator.Anomaly, Long> =
        counts.mapValues { it.value.get() }

    fun resetForTest() {
        counts.clear()
    }
}

/** open 后观测一次 Range 响应：纯校验 + 计数上报，结论不参与 open 成败判定（调用方原样返回
 * open 的长度）。 */
internal fun observeRangeResponse(
    position: Long,
    requestedLength: Long?,
    headers: Map<String, List<String>>,
    onAnomaly: (Set<RangeResponseValidator.Anomaly>) -> Unit = { anomalies ->
        RangeAnomalyCounter.record(anomalies)
        runCatching {
            Log.w(
                LogRedactor.PLAYBACK_LOG_TAG,
                "range response anomaly=${anomalies.joinToString(",") { it.name }}",
            )
        }
    },
): RangeResponseValidator.Observation {
    val observation = RangeResponseValidator.inspect(
        statusCode = null,
        position = position,
        requestedLength = requestedLength,
        headers = headers,
    )
    observation.anomalies.takeIf { it.isNotEmpty() }?.let(onAnomaly)
    return observation
}

/** 按 URL 注入请求头（User-Agent / Referer / Cookie 等），
 * 用于防止直链 403。 */
internal class HeaderInjectingDataSource(
    private val factoryFor: (Map<String, String>) -> DataSource,
    private val headersFor: (Uri) -> Map<String, String>,
    /** 直链 → ekey：非空走加密流解密（坤音同链），空走明文原样 */
    private val ekeyFor: (Uri) -> String? = { null },
    /** 网络字节计量回调（流量报告）：只计 http/https 读到的字节，本地文件不计。 */
    private val onNetworkBytes: ((Long) -> Unit)? = null,
    /** 已全关（见类注释）：只保留签名兼容，传入不使用 */
    @Suppress("UNUSED_PARAMETER")
    backupUrlFor: ((Uri) -> String?)? = null,
    /** 请求头登记表；生产路径传共享实例，跨 DataSource 实例保留旧头 */
    private val headerRegistry: HeaderRegistry = HeaderRegistry(),
    private val streamKindRegistry: StreamKindRegistry = StreamKindRegistry(),
    /** 计量回调的执行方式；默认移到后台单线程，单测可注入同步执行 */
    private val meteringDispatcher: ((Long) -> Unit, Long) -> Unit =
        { callback, bytes -> HeaderAwareDataSources.dispatchMetering(callback, bytes) },
    /** Range 异常上报；null 用默认计数+日志，单测可注入收集器 */
    private val onRangeAnomaly:
        ((Set<RangeResponseValidator.Anomaly>) -> Unit)? = null,
) : DataSource {

    private var delegate: DataSource? = null

    /** 本次 open 的解密器与绝对读位置：seek 重开按 DataSpec.position 对齐分段 */
    private var decryptor: Qmc2Decryptor? = null
    private var readPosition: Long = 0L
    private var openUrl: String = ""
    private var verifiedEncrypted: Boolean? = null

    /** 当前 delegate 是否走网络（本地文件读字节不算流量） */
    @Volatile
    private var delegateIsNetwork: Boolean = false

    /** 本地文件（content/file 等非 http scheme）的委托工厂；null 时只支持 http */
    var localFactory: DataSource.Factory? = null
    private val listeners = mutableListOf<TransferListener>()

    private val metering = NetworkBytesAggregator()

    override fun addTransferListener(transferListener: TransferListener) {
        // 同一监听重复注册只登记一次：旧写法每次都转发给 delegate，
        // DefaultHttpDataSource 内部列表重复累积，带宽统计被重复回调（桥接重复注册）。
        transferListener.takeUnless { it in listeners }?.let {
            listeners += it
            delegate?.addTransferListener(it)
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        // 二次 open 先关旧 delegate 并上报上一段计量余量，
        // 否则连接泄漏、余量还会串到下一首的归因里
        flushMetering()
        runCatching { delegate?.close() }
        delegate = null
        val scheme = dataSpec.uri.scheme?.lowercase()
        delegateIsNetwork = scheme == "http" || scheme == "https"
        openUrl = dataSpec.uri.toString()
        verifiedEncrypted = streamKindRegistry.verified(openUrl)
        decryptor = ekeyFor(dataSpec.uri)
            ?.takeUnless { verifiedEncrypted == false }
            ?.let { Qmc2Decryptor.fromEkey(it) }
        readPosition = dataSpec.position
        // 主链失败原样上抛（无备用切换，旧版口径），进播放器自愈链
        val length = openDelegate(dataSpec)
        // 观测式 Range 校验：只计数上报不拦截，open 结果原样返回；
        // 本地文件不查（无响应头，seek 不是 Range 请求）
        runCatching {
            when {
                !delegateIsNetwork -> Unit
                onRangeAnomaly != null -> observeRangeResponse(
                    position = dataSpec.position,
                    requestedLength = dataSpec.length.takeIf { it >= 0 },
                    headers = responseHeaders,
                    onAnomaly = onRangeAnomaly,
                )
                else -> observeRangeResponse(
                    position = dataSpec.position,
                    requestedLength = dataSpec.length.takeIf { it >= 0 },
                    headers = responseHeaders,
                )
            }
        }
        return length
    }

    private fun openDelegate(dataSpec: DataSpec): Long {
        // 拉流不查明文（旧版口径）：http/https 直链都直接播，「允许明文 http」开关只管网关接口请求，不许堵已取到的链；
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
            delegate?.takeIf { it === created }?.let { delegate = null }
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val current = delegate ?: throw IOException("DataSource 未 open")
        // 中途断流原样上抛，不切备用链续读（旧版口径，见类注释）
        var read = current.read(buffer, offset, length)
        // 首块分流：ekey 误报的明文链不能盲解成垃圾。首读不足 16 字节
        // 先补读到能验头再返回（DataSource 允许一次返回多块）。
        Unit.takeIf {
            read > 0 && readPosition == 0L && decryptor != null &&
                verifiedEncrypted == null
        }?.let {
            while (read in 1 until minOf(length, 16)) {
                val more = current.read(buffer, offset + read, length - read)
                more.takeIf { it > 0 }?.let { read += it } ?: break
            }
            val head = buffer.copyOfRange(offset, offset + minOf(read, 16))
            when (StreamDecryptPolicy.decide(head, verifiedEncrypted)) {
                StreamDecryptPolicy.Decision.PLAIN -> {
                    verifiedEncrypted = false
                    streamKindRegistry.record(openUrl, encrypted = false)
                    decryptor = null
                }
                StreamDecryptPolicy.Decision.DECRYPT -> {
                    verifiedEncrypted = true
                    streamKindRegistry.record(openUrl, encrypted = true)
                }
                StreamDecryptPolicy.Decision.UNDECIDED -> Unit
            }
        }
        read.takeIf { it > 0 }?.let { count ->
            decryptor?.decrypt(buffer, offset, count, readPosition)
            readPosition += count
        }
        read.takeIf { it > 0 && delegateIsNetwork }?.let {
            // 只聚合不落盘：攒够阈值才经 dispatcher 移线程上报；
            // 计量失败绝不打断播放
            metering.add(it.toLong())?.let { bytes ->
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

    // lazy：UA 是敏感串要 native 解密，解密入口 app 启动才注入；
    // object 初始化期急解会在无 app 的进程（仪器测试）毒化整个类，首次拉流再解
    private val DEFAULT_USER_AGENT: String by lazy {
        com.yieyu.core.domain.util.HttpDefaults.USER_AGENT
    }

    /** 共享请求头登记表：DataSource 实例随媒体源重建，旧头要跨实例保留 */
    private val sharedHeaderRegistry = HeaderRegistry()
    private val sharedStreamKindRegistry = StreamKindRegistry()

    /** 计量回调专用后台单线程：流量落盘（同步锁/持久化）不在 Loader 线程做。单线程保证上报顺序；daemon 不挡进程退出，
     * 退出时未上报的余量最多丢一个聚合窗口，流量报告可接受。 */
    private val meteringExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yieyu-metering").apply { isDaemon = true }
    }

    internal fun dispatchMetering(callback: (Long) -> Unit, bytes: Long) {
        runCatching {
            meteringExecutor.execute { runCatching { callback(bytes) } }
        }
    }

    /** 拉流默认走旧版口径 DefaultHttpDataSource（见[LegacyStreamingPolicy]：
     * 跨协议重定向跟随、20/25 秒超时），三处播放器都不传 [okHttpClient]。 */
    fun create(
        context: Context? = null,
        headersFor: (Uri) -> Map<String, String>,
        userAgent: String? = null,
        onNetworkBytes: ((Long) -> Unit)? = null,
        okHttpClient: OkHttpClient? = null,
        backupUrlFor: ((Uri) -> String?)? = null,
        ekeyFor: (Uri) -> String? = { null },
    ): DataSource.Factory = DataSource.Factory {
        HeaderInjectingDataSource(
            onNetworkBytes = onNetworkBytes,
            backupUrlFor = backupUrlFor,
            ekeyFor = ekeyFor,
            headerRegistry = sharedHeaderRegistry,
            streamKindRegistry = sharedStreamKindRegistry,
            factoryFor = { headers ->
                // 显式 UA 优先：headers 里的 User-Agent 不被默认 UA 覆盖
                val fallback = userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
                val resolved = RequestHeaderPolicy.resolve(headers, fallback)
                okHttpClient?.let { client ->
                    // Factory 每次 open 新建、client 全局共享：请求头按 URL 现注入，
                    // 连接池/DNS/TLS 会话都在 client 里复用，不随 Factory 重建丢失。
                    OkHttpDataSource.Factory(client)
                        .setUserAgent(resolved.userAgent)
                        .setDefaultRequestProperties(resolved.properties)
                        .createDataSource()
                } ?: run {
                    // 旧版拉流：DefaultHttpDataSource + 跨协议重定向跟随+ 20/25 秒超时（见
                    // LegacyStreamingPolicy）。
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
            context?.let { localFactory = DefaultDataSource.Factory(it) }
        }
    }
}
