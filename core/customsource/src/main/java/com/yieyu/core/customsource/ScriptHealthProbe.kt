package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.util.asBit
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request

/** 脚本探活评分（2026-12-14 夜雨拍板吸收 MPDL 结构）：诊断路径专用——设置/脚本管理里手动触发，串行有界，
 * 绝不进播放热路径；评分只展示，绝不改用户排的脚本顺序。 */

/** 探活拿到的真实响应事实（评分输入，不含直链本身） */
data class ScriptProbeFacts(
    /** 最终 HTTP 状态码；网络层失败为 0 */
    val httpCode: Int,
    /** 跟随的重定向跳数 */
    val redirectHops: Int,
    val contentType: String?,
    /** 总大小字节（Content-Range 总长优先，其次 Content-Length）；未知 null */
    val totalBytes: Long?,
    /** 读到的音频头字节（上限 [ScriptHealthProber.HEAD_BYTES]） */
    val head: ByteArray,
    val elapsedMs: Long,
    /** 网络层失败原因（httpCode=0 时） */
    val networkError: String? = null,
    /** https 升级版拉不动、回退原 http 才探通（与真实拉流回退同口径） */
    val viaCleartextFallback: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is ScriptProbeFacts && httpCode == other.httpCode &&
            redirectHops == other.redirectHops &&
            contentType == other.contentType &&
            totalBytes == other.totalBytes &&
            head.contentEquals(other.head) &&
            elapsedMs == other.elapsedMs &&
            networkError == other.networkError &&
            viaCleartextFallback == other.viaCleartextFallback

    override fun hashCode(): Int =
        31 * httpCode + head.contentHashCode()
}

/** 音频头识别结果：格式名 + 是否真音频头（占位/HTML/JSON 都不算） */
enum class AudioHeadKind(val label: String) {
    FLAC("FLAC"),
    MP3("MP3"),
    OGG("Ogg"),
    M4A("M4A"),
    WAV("WAV"),
    UNKNOWN("未知"),
    ;

    val isAudio: Boolean get() = this != UNKNOWN
}

object ScriptHealthScorer {

    /** 按真实格式魔数识别音频头：fLaC / ID3 / 帧同步 / OggS / ftyp / RIFF */
    fun sniffHead(head: ByteArray): AudioHeadKind = when {
        head.startsWithAscii("fLaC") -> AudioHeadKind.FLAC
        head.startsWithAscii("ID3") -> AudioHeadKind.MP3
        head.startsWithAscii("OggS") -> AudioHeadKind.OGG
        head.size >= 8 && head.copyOfRange(4, 8).contentEquals("ftyp".toByteArray()) ->
            AudioHeadKind.M4A
        head.startsWithAscii("RIFF") -> AudioHeadKind.WAV
        // MP3 帧同步：11 位同步头且层/码率位合法（防随机字节误认）
        head.size >= 2 &&
            (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xE0) == 0xE0 &&
            (head[1].toInt() and 0x06) != 0 -> AudioHeadKind.MP3
        else -> AudioHeadKind.UNKNOWN
    }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean {
        val bytes = prefix.toByteArray(Charsets.US_ASCII)
        return size >= bytes.size &&
            copyOfRange(0, bytes.size).contentEquals(bytes)
    }

    /** 评分 0..100（纯函数）：出链且头是真音频、大小与时长码率合理、响应快 = 高分；HTTP 失败/非音频头（占位、
     * 错误页）直接低分。只展示，不参与任何排序/解析决策。 */
    fun score(facts: ScriptProbeFacts, song: Song, quality: AudioQuality): ScriptHealth {
        val headKind = sniffHead(facts.head)
        val reasons = mutableListOf<String>()
        var points = 0
        when {
            facts.httpCode == 200 || facts.httpCode == 206 -> {
                points += 35
                reasons += "直链 HTTP ${facts.httpCode}"
            }
            facts.httpCode == 0 -> reasons += "直链拉不动：" +
                sanitizeHealthDetail(facts.networkError ?: "网络错误")
            else -> reasons += "直链 HTTP ${facts.httpCode}"
        }
        when {
            headKind.isAudio -> {
                points += 35
                reasons += "音频头 ${headKind.label}"
            }
            facts.head.isEmpty() -> reasons += "没读到音频头"
            else -> reasons += "响应头不是音频（疑似占位/错误页）"
        }
        val type = facts.contentType.orEmpty().lowercase()
        when {
            type.startsWith("audio/") || type == "application/octet-stream" -> {
                points += 10
                reasons += "Content-Type $type"
            }
            type.isNotEmpty() -> reasons += "Content-Type $type"
            else -> reasons += "无 Content-Type"
        }
        // 大小/时长核对：总大小折算码率落在真实音频区间才算合理
        // （试听占位/截断文件码率或大小会明显对不上整曲时长）
        val total = facts.totalBytes
        val durationSec = song.durationMs / 1000.0
        when {
            total == null || total <= 0L -> reasons += "服务端没给总大小"
            durationSec <= 0.0 -> {
                points += 5
                reasons += "总大小 ${total / 1024}KB（样本无时长，未核码率）"
            }
            else -> {
                val kbps = total * 8.0 / durationSec / 1000.0
                val plausible = kbps in PLAUSIBLE_KBPS
                points += plausible.asBit() * 15
                reasons += listOf(
                    "大小与时长对不上（约 ${kbps.toInt()}kbps，疑似试听/截断）",
                    "大小与时长吻合（约 ${kbps.toInt()}kbps）",
                )[plausible.asBit()]
            }
        }
        when {
            facts.elapsedMs <= FAST_MS -> {
                points += 5
                reasons += "响应 ${facts.elapsedMs}ms"
            }
            else -> reasons += "响应偏慢 ${facts.elapsedMs}ms"
        }
        "重定向 ${facts.redirectHops} 跳"
            .takeIf { facts.redirectHops > 0 }?.let(reasons::add)
        "https 拉不动，回退明文 http 可播"
            .takeIf { facts.viaCleartextFallback }?.let(reasons::add)
        val clamped = points.coerceIn(0, 100)
        return ScriptHealth(
            score = clamped,
            grade = gradeOf(clamped),
            detail = reasons.joinToString(" · "),
            checkedAtMs = System.currentTimeMillis(),
            qualityLabel = quality.label,
        )
    }

    fun gradeOf(score: Int): String = when {
        score >= 85 -> "健康"
        score >= 60 -> "可用"
        score >= 35 -> "可疑"
        else -> "不可用"
    }

    /** 真实音频码率合理区间（kbps）：低于此多半占位，高于此多半不是音频 */
    val PLAUSIBLE_KBPS = 24.0..3200.0
    const val FAST_MS = 3_000L
}

/** 探活 detail 脱敏：异常 message 常带完整签名直链（OkHttp 失败文案含 URL），
 * detail 会落盘展示，完整直链（路径+签名查询串）绝不进 detail。 */
fun sanitizeHealthDetail(text: String): String {
    val out = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val schemeEnd = when {
            text.startsWith("https://", index) -> index + "https://".length
            text.startsWith("http://", index) -> index + "http://".length
            else -> -1
        }
        schemeEnd.takeIf { it >= 0 }?.let { scheme ->
            // URL token 到空白/引号为止；只保留 scheme://host
            var tokenEnd = scheme
            while (tokenEnd < text.length &&
                !text[tokenEnd].isWhitespace() &&
                text[tokenEnd] !in "\"'<>)]"
            ) {
                tokenEnd++
            }
            var hostEnd = scheme
            while (hostEnd < tokenEnd && text[hostEnd] !in "/?#") hostEnd++
            out.append(text, index, hostEnd).append("/…")
            index = tokenEnd
        } ?: run {
            out.append(text[index])
            index++
        }
    }
    return LogRedactor.redact(out.toString())
}

/** 直链探活执行器：手动跟重定向（逐跳过返回地址封禁校验，与脚本返回直链同一把锁）、Range 只读头、
 * 不带任何 cookie。 */
class ScriptHealthProber(
    private val client: OkHttpClient,
) {
    suspend fun probe(
        url: String,
        fallbackUrl: String?,
        song: Song,
        quality: AudioQuality,
    ): ScriptHealth {
        val facts = probeFacts(url, fallbackUrl)
        return ScriptHealthScorer.score(facts, song, quality)
    }

    /** 与真实拉流同顺序：先探升级后的 https，拉不动才探原 http 回退（http-only CDN 不判死好结果）。 */
    suspend fun probeFacts(
        url: String,
        fallbackUrl: String? = null,
    ): ScriptProbeFacts {
        val startedAt = System.currentTimeMillis()
        val deadlineMs = startedAt + TOTAL_BUDGET_MS
        val primary = probeOne(url, startedAt, deadlineMs)
        val fallback = fallbackUrl
            ?.takeIf { it != url && primary.httpCode !in SUCCESS_CODES }
            ?: return primary
        return probeOne(fallback, startedAt, deadlineMs)
            .takeIf { it.httpCode in SUCCESS_CODES }
            ?.copy(viaCleartextFallback = true)
            ?: primary
    }

    private suspend fun probeOne(
        url: String,
        startedAt: Long,
        deadlineMs: Long,
    ): ScriptProbeFacts {
        fun facts(networkError: String, hops: Int) = ScriptProbeFacts(
            httpCode = 0,
            redirectHops = hops,
            contentType = null,
            totalBytes = null,
            head = ByteArray(0),
            elapsedMs = System.currentTimeMillis() - startedAt,
            networkError = sanitizeHealthDetail(networkError),
        )
        var current = try {
            SandboxHttpPolicy.validateReturnedUrl(url)
        } catch (e: CustomSourceException) {
            // 直链本身指向封禁地址：走事实评分如实归因，
            // 不抛给上层误标「样本歌解析失败」
            return facts("直链目标地址被封禁，已拦截", hops = 0)
        }
        var hops = 0
        while (true) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            remainingMs.takeIf { it <= 0L }?.let {
                return facts(
                    "探活总预算 ${TOTAL_BUDGET_MS / 1000} 秒用完",
                    hops,
                )
            }
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", USER_AGENT)
                .header("Range", "bytes=0-${HEAD_BYTES - 1}")
                .get()
                .build()
            val hopClient = client.sandboxHardened(
                remainingMs = minOf(remainingMs, CALL_TIMEOUT_MS),
                // 返回直链口径与 validateReturnedUrl 一致放行明文；摘基础守卫对齐真实拉流
                allowCleartext = { true },
                detachCleartextGuard = true,
            )
            val outcome = try {
                executeCallCancellable(hopClient.newCall(request)) { response ->
                    val location = response.header("Location")
                    when {
                        response.isRedirect && location != null &&
                            hops < MAX_REDIRECTS ->
                            RedirectTarget(
                                response.request.url.resolve(location)?.toString()
                                    ?: throw IOException("重定向地址非法"),
                            )
                        else -> {
                            val head = response.body?.byteStream()?.use { stream ->
                                stream.readNBytesCompat(HEAD_BYTES)
                            } ?: ByteArray(0)
                            ScriptProbeFacts(
                                httpCode = response.code,
                                redirectHops = hops,
                                contentType = response.header("Content-Type"),
                                totalBytes = totalBytesOf(response),
                                head = head,
                                elapsedMs = System.currentTimeMillis() - startedAt,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 探活失败本身就是结果：记事实低分展示，不抛给 UI
                // 当崩溃；message 先脱敏，完整签名直链不进 detail
                facts(e.message ?: e.javaClass.simpleName, hops)
            }
            when (outcome) {
                is ScriptProbeFacts -> return outcome
                is RedirectTarget -> {
                    // 每一跳重新过封禁校验：重定向不能把探活带去元数据端点；撞封禁走事实评分如实归因，不冒充解析失败
                    current = try {
                        SandboxHttpPolicy.validateReturnedUrl(outcome.url)
                    } catch (e: CustomSourceException) {
                        return facts("直链重定向到被封禁地址，已拦截", hops + 1)
                    }
                    hops++
                }
            }
        }
    }

    private data class RedirectTarget(val url: String)

    /** 总大小：Content-Range 的总长优先（206 时 Content-Length 只是片段长） */
    private fun totalBytesOf(response: okhttp3.Response): Long? {
        val range = response.header("Content-Range")
        val total = range?.substringAfterLast('/')?.trim()?.toLongOrNull()
        return total?.takeIf { it > 0L }
            ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
    }

    companion object {
        /** 与评分口径一致的探通状态码：不在此列才回退原 http */
        private val SUCCESS_CODES = setOf(200, 206)
        const val MAX_REDIRECTS = 5
        const val HEAD_BYTES = 64 * 1024
        const val CALL_TIMEOUT_MS = 10_000L

        /** 一次探活总预算（跨重定向跳共享）：诊断路径有界，不拖设置页 */
        const val TOTAL_BUDGET_MS = 20_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    }
}

/** InputStream.readNBytes 是 API 33+，minSdk 更低时手写限长读 */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var total = 0
    generateSequence {
        total.takeIf { it < limit }
            ?.let { read(buffer, it, limit - it).takeIf { read -> read >= 0 } }
    }.forEach { total += it }
    return buffer.copyOf(total)
}
