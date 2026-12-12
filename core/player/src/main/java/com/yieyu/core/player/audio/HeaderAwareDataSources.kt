package com.yieyu.core.player.audio

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.yieyu.core.domain.util.CleartextPolicy
import com.yieyu.core.player.UrlNotReadyException
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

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
 * 主备直链切换口径（纯逻辑，单测守）：主链失败时什么情况
 * 可以切备用链。只切一次、只切 http(s)、备用与主链不同才切；
 * UrlNotReady 是懒解析未就绪（走 warmUp 重解析），切备用链
 * 无意义且会掩盖它，必须原样上抛。
 */
internal object BackupUrlPolicy {

    fun backupToTry(primaryUrl: String, backupUrl: String?, alreadyTried: Boolean): String? {
        if (alreadyTried || backupUrl.isNullOrBlank() || backupUrl == primaryUrl) return null
        val scheme = backupUrl.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        return backupUrl
    }

    fun isSwitchableFailure(error: Throwable): Boolean =
        error is IOException && error !is UrlNotReadyException
}

/**
 * 播放直链的明文守卫（与网关请求同一口径，见 [CleartextPolicy]）：
 * 本机/局域网 http 自动放行，公网 http 需用户打开「允许明文 http」。
 *
 * 播放派生 client 此前把拦截器全摘了（躲计量双计），结果公网 http
 * 直链绕过开关直接播——开关形同虚设。计量/凭据拦截器仍不挂，
 * 只把这一道明文检查加回来；application + network 两层都挂，
 * 重定向每一跳都查（本地 http 302 到公网 http 同样拦）。
 */
class PlaybackCleartextInterceptor(
    private val allowCleartext: () -> Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (CleartextPolicy.shouldBlock(url.isHttps, allowCleartext(), url.host)) {
            throw IOException(CleartextPolicy.explain(url.toString()))
        }
        return chain.proceed(request)
    }
}

/**
 * 按 URL 注入请求头（User-Agent / Referer / Cookie 等），用于防止直链 403。
 * ExoPlayer 每次 open 前都会走这里，所以解析出直链后再登记头也能生效。
 *
 * 主备切换：[backupUrlFor] 给出同流备用 CDN 直链时，主链 open
 * 失败（403/连接失败等）或 read 中途断流，自动切备用链继续，
 * 不必整首重解析、不打断播放。read 中途切换按已读字节数做
 * Range 偏移续读（同流同内容，偏移语义成立）；只切一次，
 * 备用链再失败原样上抛进播放器自愈链。
 */
class HeaderInjectingDataSource(
    private val factoryFor: (Map<String, String>) -> DataSource,
    private val headersFor: (Uri) -> Map<String, String>,
    /**
     * 网络字节计量回调（流量报告）：只在 http/https 读到字节时调用，
     * 本地文件不计。回调在 Loader 线程，必须轻量非阻塞。
     */
    private val onNetworkBytes: ((Long) -> Unit)? = null,
    /** 主直链 → 同流备用直链；null/不传 = 无备用链，行为与旧版一致 */
    private val backupUrlFor: ((Uri) -> String?)? = null,
) : DataSource {

    private var delegate: DataSource? = null

    /** 当前 delegate 是否走网络（本地文件读字节不算流量） */
    @Volatile
    private var delegateIsNetwork: Boolean = false

    /** 本地文件（content/file 等非 http scheme）的委托工厂；null 时只支持 http */
    var localFactory: DataSource.Factory? = null
    private val listeners = mutableListOf<TransferListener>()

    // 主备切换状态（Loader 线程单线程访问，无需同步）
    private var openSpec: DataSpec? = null
    private var backupTried: Boolean = false
    private var bytesRead: Long = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        // 二次 open 先关旧 delegate，否则连接泄漏
        runCatching { delegate?.close() }
        delegate = null
        openSpec = dataSpec
        backupTried = false
        bytesRead = 0L
        val scheme = dataSpec.uri.scheme?.lowercase()
        delegateIsNetwork = scheme == "http" || scheme == "https"
        return try {
            openDelegate(dataSpec)
        } catch (e: Exception) {
            // 主链 open 失败（403/连不上）：有备用链就切过去再 open，
            // 备用链的失败原样上抛，不叠加主链错误掩盖真实原因
            val backup = switchableBackup(dataSpec, e) ?: throw e
            backupTried = true
            openDelegate(dataSpec.buildUpon().setUri(Uri.parse(backup)).build())
        }
    }

    private fun openDelegate(dataSpec: DataSpec): Long {
        // 拉流不查明文（旧版口径）：http/https 直链都直接播，
        // 「允许明文 http」开关只管网关接口请求，不许堵已取到的链。
        val created = if (delegateIsNetwork || localFactory == null) {
            factoryFor(headersFor(dataSpec.uri))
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

    /** 当前失败可否切备用链；可切返回备用 URL，否则 null */
    private fun switchableBackup(dataSpec: DataSpec, error: Throwable): String? {
        if (!delegateIsNetwork || !BackupUrlPolicy.isSwitchableFailure(error)) return null
        val backup = backupUrlFor?.invoke(dataSpec.uri) ?: return null
        return BackupUrlPolicy.backupToTry(dataSpec.uri.toString(), backup, backupTried)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val current = delegate ?: throw IOException("DataSource 未 open")
        val read = try {
            current.read(buffer, offset, length)
        } catch (e: Exception) {
            // 中途断流：切备用链按已读位置续读一次。位置 = 本次 open
            // 的起始偏移 + 已读字节（同流同内容，Range 偏移成立）；
            // length 上限随之扣减已读部分，不越过原请求范围。
            val spec = openSpec ?: throw e
            val backup = switchableBackup(spec, e) ?: throw e
            backupTried = true
            runCatching { current.close() }
            delegate = null
            val resumeSpec = spec.buildUpon()
                .setUri(Uri.parse(backup))
                .setPosition(spec.position + bytesRead)
                .apply {
                    if (spec.length != androidx.media3.common.C.LENGTH_UNSET.toLong()) {
                        setLength((spec.length - bytesRead).coerceAtLeast(0L))
                    }
                }
                .build()
            openDelegate(resumeSpec)
            return read(buffer, offset, length)
        }
        if (read > 0) {
            bytesRead += read
            if (delegateIsNetwork) {
                // 计量失败绝不打断播放
                runCatching { onNetworkBytes?.invoke(read.toLong()) }
            }
        }
        return read
    }

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
        openSpec = null
    }

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()
}

object HeaderAwareDataSources {

    private val DEFAULT_USER_AGENT: String = com.yieyu.core.domain.util.HttpDefaults.USER_AGENT

    /**
     * 拉流默认走旧版口径 DefaultHttpDataSource（见
     * [LegacyStreamingPolicy]：跨协议重定向跟随、20/25 秒超时），
     * 三处播放器都不传 [okHttpClient]。该参数只保留给单测/将来
     * 显式选择 OkHttp 的调用方；真要传，必须传摘掉计量/凭据
     * 拦截器的派生 client 并重挂 [PlaybackCleartextInterceptor]，
     * 且跨协议重定向口径由那个 client 自己决定——生产路径不用它。
     *
     * [backupUrlFor] 非空时主链失败自动切同流备用链
     * （见 [HeaderInjectingDataSource]）；备用链请求头按备用 URL
     * 查 [headersFor]，解析层登记时已把主链头同口径登记到备用
     * URL 上（UrlResolver.put），Referer/UA 不因切换丢失。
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
