package com.yieyu.core.player.audio

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * 按 URL 注入请求头（User-Agent / Referer / Cookie 等），用于防止直链 403。
 * ExoPlayer 每次 open 前都会走这里，所以解析出直链后再登记头也能生效。
 */
class HeaderInjectingDataSource(
    private val factoryFor: (Map<String, String>) -> DataSource,
    private val headersFor: (Uri) -> Map<String, String>,
) : DataSource {

    private var delegate: DataSource? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val created = factoryFor(headersFor(dataSpec.uri))
        listeners.forEach { created.addTransferListener(it) }
        delegate = created
        return created.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        requireNotNull(delegate) { "DataSource 未 open" }.read(buffer, offset, length)

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
    }

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()
}

object HeaderAwareDataSources {

    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    fun create(
        headersFor: (Uri) -> Map<String, String>,
        userAgent: String? = null,
    ): DataSource.Factory = DataSource.Factory {
        HeaderInjectingDataSource(
            factoryFor = { headers ->
                DefaultHttpDataSource.Factory()
                    .setUserAgent(userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT)
                    .setDefaultRequestProperties(headers)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(20_000)
                    .setReadTimeoutMs(25_000)
                    .createDataSource()
            },
            headersFor = headersFor,
        )
    }
}
