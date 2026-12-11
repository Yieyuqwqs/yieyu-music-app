package com.yieyu.core.player.audio

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * 按 URL 注入请求头（User-Agent / Referer / Cookie 等），用于防止直链 403。
 * ExoPlayer 每次 open 前都会走这里，所以解析出直链后再登记头也能生效。
 */
class HeaderInjectingDataSource(
    private val factoryFor: (Map<String, String>) -> DataSource,
    private val headersFor: (Uri) -> Map<String, String>,
    /**
     * 网络字节计量回调（流量报告）：只在 http/https 读到字节时调用，
     * 本地文件不计。回调在 Loader 线程，必须轻量非阻塞。
     */
    private val onNetworkBytes: ((Long) -> Unit)? = null,
) : DataSource {

    private var delegate: DataSource? = null

    /** 当前 delegate 是否走网络（本地文件读字节不算流量） */
    @Volatile
    private var delegateIsNetwork: Boolean = false

    /** 本地文件（content/file 等非 http scheme）的委托工厂；null 时只支持 http */
    var localFactory: DataSource.Factory? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        // 二次 open 先关旧 delegate，否则连接泄漏
        runCatching { delegate?.close() }
        delegate = null
        val scheme = dataSpec.uri.scheme?.lowercase()
        delegateIsNetwork = scheme == "http" || scheme == "https"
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

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = (delegate ?: throw java.io.IOException("DataSource 未 open"))
            .read(buffer, offset, length)
        if (read > 0 && delegateIsNetwork) {
            // 计量失败绝不打断播放
            runCatching { onNetworkBytes?.invoke(read.toLong()) }
        }
        return read
    }

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
    }

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()
}

object HeaderAwareDataSources {

    private val DEFAULT_USER_AGENT: String = com.yieyu.core.domain.util.HttpDefaults.USER_AGENT

    fun create(
        context: Context? = null,
        headersFor: (Uri) -> Map<String, String>,
        userAgent: String? = null,
        onNetworkBytes: ((Long) -> Unit)? = null,
    ): DataSource.Factory = DataSource.Factory {
        HeaderInjectingDataSource(
            onNetworkBytes = onNetworkBytes,
            factoryFor = { headers ->
                DefaultHttpDataSource.Factory()
                    .setUserAgent(userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT)
                    .setDefaultRequestProperties(headers)
                    // 跨协议重定向会把 Cookie/Referer 等请求头带到 http 明文或第三方主机，关掉。
                    // 直链本身是 http 时首请求不受影响（用户允许明文的回退路径仍可用）。
                    .setAllowCrossProtocolRedirects(false)
                    .setConnectTimeoutMs(20_000)
                    .setReadTimeoutMs(25_000)
                    .createDataSource()
            },
            headersFor = headersFor,
        ).apply {
            if (context != null) {
                localFactory = DefaultDataSource.Factory(context)
            }
        }
    }
}
