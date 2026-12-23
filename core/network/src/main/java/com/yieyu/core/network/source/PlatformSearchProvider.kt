package com.yieyu.core.network.source

import com.yieyu.core.domain.lyric.WordLyricFormat
import com.yieyu.core.domain.model.AlbumSummary
import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.account.PlatformAccountStore
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 各平台搜索结果归一后的歌曲（字段缺失用 null/0，不编造） */
data class PlatformSong(
    val id: String,
    val name: String,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    /** 专辑 id（平台自己的形态）；接口不给/给 0 时为 null，不编造 */
    val albumId: String? = null,
    /** 第一位歌手 id；同上 */
    val artistId: String? = null,
    val cover: String? = null,
    val durationMs: Long = 0L,
    /** 附属接口的第二种 id（QQ 数字 songid / 哔哩 aid / 酷狗 album_audio_id），见 Song.platformAltId */
    val altId: String? = null,
    /** 专辑发行年份；目前只有网易云搜索/详情给，其余平台如实 null */
    val releaseYear: Int? = null,
    /** 平台给的版权/付费标记（如网易云 fee 的 VIP），透传到 Song.tags */
    val tags: List<String> = emptyList(),
) {
    val artist: String get() = artists.joinToString("/")
}

/** 一页搜索结果。分页语义单一口径：[total] 是平台报的绝对总数；平台没给总数时为 0（未知），
 * 不许拿本页条数/合成相对数冒充——上层按绝对总数算 hasMore，相对数会把分页截断在半路。 */
data class PlatformSearchPage(
    val songs: List<PlatformSong>,
    val total: Int,
    val hasMore: Boolean? = null,
)

/** 歌词原文（三条时间轴各自独立，交给上层用解析器对齐） */
data class PlatformLyric(
    val lrc: String? = null,
    val translation: String? = null,
    /** 逐字原文（网易 YRC / 酷狗 KRC 明文），格式见 [wordFormat] */
    val word: String? = null,
    val wordFormat: WordLyricFormat? = null,
    val roma: String? = null,
) {
    val isEmpty: Boolean
        get() = lrc.isNullOrBlank() && translation.isNullOrBlank() &&
            word.isNullOrBlank() && roma.isNullOrBlank()
}

/** 一个平台的客户端搜索能力。分工不变：搜索 / 联想 / 歌词 / 封面在客户端直连公开接口（不带密钥），
 * id → 直链交给解析服务。 */
interface PlatformSearchProvider {
    val platform: MusicPlatform

    /** 本平台支持的搜索类型。默认只有歌曲；有真目录搜索接口的平台（目前网易云 type=10/100/1000 实
     * 测匿名可得）覆写声明， UI 只展示声明过的类型，不对不支持的平台发目录搜索请求。 */
    val supportedSearchKinds: Set<SearchKind> get() = setOf(SearchKind.SONG)

    suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage

    /** 专辑搜索；未声明 [SearchKind.ALBUM] 的平台不覆写，返回空页 */
    suspend fun searchAlbums(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<AlbumSummary> = CatalogSearchPage()

    /** 歌手搜索；未声明 [SearchKind.ARTIST] 的平台不覆写，返回空页 */
    suspend fun searchArtists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<ArtistSummary> = CatalogSearchPage()

    /** 歌单搜索；未声明 [SearchKind.PLAYLIST] 的平台不覆写，返回空页 */
    suspend fun searchPlaylists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<OnlinePlaylist> = CatalogSearchPage()

    /** 按歌词片段搜。默认退回关键词搜索（多数平台没有歌词搜索接口，命中校验在上层取词完成）；
     * 有真歌词搜索的平台（网易云）覆写。 */
    suspend fun searchByLyric(fragment: String, pageSize: Int): PlatformSearchPage =
        search(fragment, page = 1, pageSize = pageSize)

    suspend fun suggest(keyword: String): List<String> = emptyList()

    /** 平台热搜词；只有匿名可得的平台实现，其余返回空（不编造） */
    suspend fun hotKeywords(): List<String> = emptyList()

    /** 按整首歌查歌词（平台 + id）；该平台无歌词接口/无此歌歌词时返回 null */
    suspend fun lyric(song: Song): PlatformLyric? = null
}

/** 平台公开接口的共享 HTTP 层：限长读、统一 UA、错误转 [SourceError]。 */
class PlatformHttp(
    client: OkHttpClient,
    private val json: Json,
    private val accountStore: PlatformAccountStore? = null,
    /** 本实例请求拿登录 cookie 的用途：直连解析 RESOLVE，
     * 搜索/歌单/元数据 SYNC_PLAYLISTS（默认）。 */
    private val credentialPurpose: CredentialPurpose =
        CredentialPurpose.SYNC_PLAYLISTS,
) {
    /** 关掉 OkHttp 自动重定向、手动跟：登录 cookie 必须每一跳按目标 host 重新判定白名单，
     * 自动重定向会把 Cookie 头原样带去跨域地址。 */
    private val client: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        // 单跳硬超时：协程取消停不下阻塞 socket 读，慢平台接口
        // 没有它会占满 readTimeout（20 秒）才放，拖死直连/搜索/换源
        .callTimeout(CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    suspend fun getText(
        url: String,
        platformLabel: String,
        headers: Map<String, String> = emptyMap(),
    ): String = requestText(url, platformLabel, headers, body = null, contentType = null)

    suspend fun postText(
        url: String,
        platformLabel: String,
        body: String,
        contentType: String = "application/json; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
    ): String = requestText(url, platformLabel, headers, body, contentType)

    /** multipart 上传（评论带图传图用）：字段 + 一个文件，cookie 注入与重定向口径同 [postText]。 */
    suspend fun postMultipartText(
        url: String,
        platformLabel: String,
        fields: Map<String, String>,
        fileField: String,
        fileName: String,
        mimeType: String,
        fileBytes: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val boundary = "----YieyuBoundary" + System.nanoTime().toString(16)
        val head = buildString {
            fields.forEach { (k, v) ->
                append("--$boundary\r\n")
                append("Content-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
            }
            append("--$boundary\r\n")
            append(
                "Content-Disposition: form-data; name=\"$fileField\"; " +
                    "filename=\"$fileName\"\r\n",
            )
            append("Content-Type: $mimeType\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        return requestBytes(
            url, platformLabel, headers,
            head + fileBytes + tail,
            "multipart/form-data; boundary=$boundary",
        )
    }

    private suspend fun requestText(
        url: String,
        platformLabel: String,
        headers: Map<String, String>,
        body: String?,
        contentType: String?,
    ): String = requestBytes(
        url, platformLabel, headers,
        body?.toByteArray(Charsets.UTF_8), contentType,
    )

    private suspend fun requestBytes(
        url: String,
        platformLabel: String,
        headers: Map<String, String>,
        body: ByteArray?,
        contentType: String?,
    ): String {
        var currentUrl = url
        var currentBody = body
        var currentHeaders = headers
        repeat(MAX_REDIRECTS + 1) { hop ->
            val request = try {
                val builder = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json, text/plain, */*")
                currentHeaders.forEach { (k, v) -> builder.header(k, v) }
                // 登录 cookie：仅 https + 平台自有域名白名单（见 PlatformAccountStore）
                val parsed = builder.build().url
                accountStore?.cookieHeaderFor(parsed.host, parsed.scheme, credentialPurpose)
                    ?.let { builder.header("Cookie", it) }
                currentBody?.let { body ->
                    builder.post(
                        body.toRequestBody(
                            (contentType ?: "application/json").toMediaType(),
                        ),
                    )
                } ?: builder.get()
                builder.build()
            } catch (e: IllegalArgumentException) {
                throw SourceError(400, "$platformLabel 请求地址非法")
            }
            val outcome = try {
                withContext(Dispatchers.IO) {
                    client.executeCancellable(request) { response ->
                        response.takeIf { it.isRedirect }
                            ?.header("Location")
                            ?.takeIf { hop < MAX_REDIRECTS }
                            ?.let { location ->
                                return@executeCancellable Redirect(
                                    request.url.resolve(location)?.toString()
                                        ?: throw SourceError(502, "$platformLabel 重定向地址非法"),
                                    response.code,
                                )
                            }
                        response.isSuccessful.takeIf { it } ?: throw SourceError(
                            response.code,
                            "$platformLabel 接口 HTTP ${response.code}",
                        )
                        val buffer = okio.Buffer()
                        var total = 0L
                        response.body?.source()?.let { source ->
                            generateSequence { source.read(buffer, READ_CHUNK) }
                                .takeWhile { it != -1L }
                                .forEach { read ->
                                    total += read
                                    total.takeIf { it > MAX_RESPONSE_BYTES }
                                        ?.let {
                                            throw SourceError(
                                                502,
                                                "$platformLabel 接口响应过大",
                                            )
                                        }
                                }
                        }
                        Body(buffer.readUtf8())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().isActive.takeIf { it }
                    ?: throw CancellationException(e.message)
                // 明文守卫的拦截文案本身可操作，原样带出去
                throw SourceError(503, e.message ?: "连不上$platformLabel")
            }
            when (outcome) {
                is Body -> return outcome.text
                is Redirect -> {
                    val crossHost = runCatching {
                        java.net.URI(outcome.url).host != java.net.URI(currentUrl).host
                    }.getOrDefault(true)
                    // 跨域只保留 Referer，其余自定义头（含任何密钥类）不带过去
                    currentHeaders = listOfNotNull(
                        currentHeaders.filterKeys {
                            it.equals("Referer", ignoreCase = true)
                        }.takeIf { crossHost },
                        currentHeaders,
                    ).first()
                    currentBody = currentBody?.takeUnless {
                        outcome.code == 303 || outcome.code in 301..302
                    }
                    currentUrl = outcome.url
                }
            }
        }
        throw SourceError(502, "$platformLabel 重定向次数过多")
    }

    private sealed interface Outcome
    private data class Body(val text: String) : Outcome
    private data class Redirect(val url: String, val code: Int) : Outcome

    /** 取 JSON 对象；不是 JSON 对象时返回 null（调用方决定算失败还是空） */
    suspend fun getJsonObject(
        url: String,
        platformLabel: String,
        headers: Map<String, String> = emptyMap(),
    ): JsonObject? {
        val text = getText(url, platformLabel, headers)
        return parseJsonObject(text, json)
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val CALL_TIMEOUT_MS = 10_000L
        private const val READ_CHUNK = 32L * 1024
        private const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        // lazy：同 HeaderAwareDataSources，类初始化期不急解密敏感串
        val USER_AGENT: String by lazy { com.yieyu.core.domain.util.HttpDefaults.USER_AGENT }

        /** 容忍 JSONP 包裹（callback({...})）与首尾空白 */
        fun parseJsonObject(text: String, json: Json): JsonObject? {
            val trimmed = text.trim()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            val body = listOfNotNull(
                trimmed.removePrefix("callback(").removeSuffix(")")
                    .takeIf {
                        trimmed.startsWith("callback(") &&
                            trimmed.endsWith(")")
                    },
                start.takeIf {
                    !trimmed.startsWith("{") && it >= 0 && end > it
                }?.let { trimmed.substring(it, end + 1) },
                trimmed.takeIf { it.startsWith("{") },
            ).firstOrNull() ?: return null
            return runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        }

        fun encode(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}

/** 可取消的 OkHttp 执行：协程取消时真取消 socket（call.cancel），
 * 而不是等阻塞 execute 跑完 callTimeout。 */
internal suspend fun <T> OkHttpClient.executeCancellable(
    request: Request,
    block: (Response) -> T,
): T {
    val call = newCall(request)
    val response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeExceptionIfActive(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val active: CancellableContinuation<Response>? =
                    continuation.takeIf { it.isActive }
                active?.resume(response) ?: response.close()
            }
        })
    }
    // 读响应体是阻塞读：同样挂取消回调断 socket。不能用 Job.invokeOnCompletion——默
    // 认只在 Job 最终完成时触发，阻塞读不返回 Job 就不完成，取消传不到连接。
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        try {
            val result = response.use(block)
            continuation.resumeIfActive(result)
        } catch (e: Throwable) {
            continuation.resumeExceptionIfActive(e)
        }
    }
}

/** 续体仍活跃才恢复：取消后恢复会抛 IllegalState，统一走这一道门 */
private fun <T> CancellableContinuation<T>.resumeIfActive(value: T) {
    takeIf { it.isActive }?.resume(value)
}

private fun <T> CancellableContinuation<T>.resumeExceptionIfActive(
    error: Throwable,
) {
    takeIf { it.isActive }?.resumeWithException(error)
}
