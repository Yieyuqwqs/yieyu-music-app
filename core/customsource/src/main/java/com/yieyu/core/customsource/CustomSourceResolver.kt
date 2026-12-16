package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.ScriptContentProvider
import com.yieyu.core.domain.util.CleartextPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 单次脚本通道解析的宿主派发上限（脚本数×音质档封口，见 resolve） */
const val MAX_SCRIPT_DISPATCHES = 6

/** 自定义源解析通道：实现 domain 的 [ChannelPlayUrlProvider] 并以 Hilt
 * @IntoSet 注册，组装层（app 的 AppModule）按用户在设置里排的解析优先级调用。 */
class CustomSourceResolver(
    private val store: CustomSourceStore,
    private val http: SandboxHttpExecutor,
) : ChannelPlayUrlProvider, ScriptContentProvider {

    override val channel: ResolveChannel = ResolveChannel.CUSTOM

    override suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl? {
        val code = LxProtocol.codeOf(song.source) ?: return null
        val candidates = store.sources.value
            .filter { it.enabled && code in it.musicUrlCodes }
            .take(MAX_ENABLED_SOURCES)
        candidates.takeIf { it.isEmpty() }?.let { return null }
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.RESOLVE_TIMEOUT_MS
        // 每个脚本的最终失败原因都留着：只报最后一个脚本的错，用户
        // 看不出排在前面的脚本为什么没出链，排查无从下手。
        val failures = mutableListOf<String>()
        // 派发总量封顶：单通道至多 MAX_SCRIPT_DISPATCHES 次脚本派发，
        // 脚本数×音质档不再乘出刷屏量级（脚本内部请求宿主管不到，只封宿主派发）
        var dispatchBudget = MAX_SCRIPT_DISPATCHES
        // 序列惰性求值：每试一个脚本前查总预算，耗尽就停（List.takeWhile 会急切全查，不能用）
        for (source in candidates.asSequence()
            .takeWhile { System.currentTimeMillis() < deadlineMs && dispatchBudget > 0 }) {
            when (val outcome = trySource(
                source, song, code, quality, deadlineMs, dispatchBudget,
            )) {
                is SourceOutcome.Success -> return outcome.playUrl(quality)
                is SourceOutcome.Failed -> {
                    dispatchBudget -= LxProtocol.MAX_LADDER_RUNGS
                    failures += "「${source.meta.name}」${outcome.error.message}"
                    // 总预算耗尽：再试别的脚本也没有时间，直接汇总
                    outcome.budgetExhausted.takeIf { it }?.let {
                        throw CustomSourceException(failures.joinToString("；"))
                    }
                }
            }
        }
        throw CustomSourceException(
            failures.ifEmpty { listOf("自定义源解析失败") }.joinToString("；"),
        )
    }

    /** 诊断入口：只让指定脚本解析这首歌（设置页手动探活/排查用，不进播放热路径）。未启用的脚本也能探——探完再决定开不开；
     * 失败原样抛，不汇总别的脚本。顺序/启用状态都不被它改动。 */
    suspend fun resolveSingleSource(
        sourceId: String,
        song: Song,
        quality: AudioQuality,
    ): PlayUrl {
        val source = store.sources.value.firstOrNull { it.id == sourceId }
            ?: throw CustomSourceException("自定义源不存在（可能已被删除）")
        val code = LxProtocol.codeOf(song.source)
            ?: throw CustomSourceException("${song.source.label}没有落雪平台码，脚本帮不上忙")
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.RESOLVE_TIMEOUT_MS
        return when (val outcome = trySource(
            source, song, code, quality, deadlineMs, Int.MAX_VALUE,
        )) {
            is SourceOutcome.Success -> outcome.playUrl(quality)
            is SourceOutcome.Failed -> throw outcome.error
        }
    }

    private sealed interface SourceOutcome {
        data class Success(
            val result: LxProtocol.ScriptPlayResult,
            val qualityWord: String,
        ) : SourceOutcome {
            /** 脚本结果 → PlayUrl：公网 http 与网关同口径升级 https、原链存 fallbackUrl，本地原样。 */
            fun playUrl(requested: AudioQuality): PlayUrl {
                val https = CleartextPolicy.toHttps(result.url)
                return PlayUrl(
                    url = https,
                    quality = LxProtocol.qualityOf(qualityWord, requested),
                    expiresAt = result.expiresAtMs,
                    headers = result.headers,
                    encrypted = result.encrypted,
                    fallbackUrl = result.url.takeIf { it != https },
                    ekey = result.ekey,
                )
            }
        }
        data class Failed(
            val error: CustomSourceException,
            val budgetExhausted: Boolean = false,
        ) : SourceOutcome
    }

    /** 单个脚本的一次解析：读脚本 → 音质梯子逐档试，成功即停 */
    private suspend fun trySource(
        source: CustomSource,
        song: Song,
        code: String,
        quality: AudioQuality,
        deadlineMs: Long,
        maxWords: Int,
    ): SourceOutcome {
        val script = try {
            store.readScript(source.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 读脚本 IO 失败只废这一个脚本，不能拖死整个通道的回退
            val error = CustomSourceException(
                "自定义源「${source.meta.name}」的脚本文件读不出：" +
                    (e.message ?: e.javaClass.simpleName),
            )
            recordErrorQuietly(source.id, error.message)
            return SourceOutcome.Failed(error)
        }
        val scriptText = script ?: run {
            val error = CustomSourceException("自定义源「${source.meta.name}」的脚本文件丢失")
            recordErrorQuietly(source.id, error.message)
            return SourceOutcome.Failed(error)
        }
        // 同一平台码可能声明两次（WY/wy 大小写变体归一后同码）：必须挑声明了 musicUrl 的那条，
        // 它的 qualitys 才作数，挑到只声明 lyric 的那条会拿错音质梯子。
        val declared = source.declaredSources
            .firstOrNull { it.code == code && it.supportsMusicUrl }
        // 梯子永不为空：没声明 qualitys 按请求档试，声明了
        // 宿主不认识的自有词（如 999k）原样派发它自己的词。
        val ladder = LxProtocol.qualityLadder(quality, declared?.qualitys ?: emptyList())
            .take(maxWords.coerceAtLeast(1))
        var sourceError: CustomSourceException? = null
        for (word in ladder) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            remainingMs.takeIf { it <= 0 }?.let {
                return SourceOutcome.Failed(
                    CustomSourceException(
                        "自定义源解析超时（总预算 ${SandboxLimits.RESOLVE_TIMEOUT_MS / 1000} 秒用完）",
                    ),
                )
            }
            val attempt = withTimeoutOrNull(remainingMs) {
                runCatchingAttempt { runScript(source, scriptText, song, code, word) }
            }
            // 总预算在这一档里耗尽（外层取消不走这里，会原样抛出）
            val attemptValue = attempt ?: run {
                val error = CustomSourceException(
                    "自定义源「${source.meta.name}」解析超时" +
                        "（总预算 ${SandboxLimits.RESOLVE_TIMEOUT_MS / 1000} 秒用完）",
                )
                recordErrorQuietly(source.id, error.message)
                return SourceOutcome.Failed(error, budgetExhausted = true)
            }
            attemptValue.onSuccess { result ->
                recordErrorQuietly(source.id, null)
                return SourceOutcome.Success(result, word)
            }
            val failure = attemptValue.exceptionOrNull() as AttemptFailure
            sourceError = failure.error
            recordErrorQuietly(source.id, failure.error.message)
            // 初始化失败/超时与音质档无关：降档重跑同一脚本只会
            // 把同样的失败再演一遍、把后面脚本的时间吃掉。
            failure.retryLowerQuality.takeUnless { it }?.let {
                return SourceOutcome.Failed(failure.error)
            }
        }
        return SourceOutcome.Failed(
            sourceError ?: CustomSourceException("自定义源解析失败"),
        )
    }

    /** 一次尝试的失败：[retryLowerQuality] 表示降一档还有意义 */
    private class AttemptFailure(
        val error: CustomSourceException,
        val retryLowerQuality: Boolean,
    ) : Exception(error.message)

    private suspend fun runCatchingAttempt(
        block: suspend () -> LxProtocol.ScriptPlayResult,
    ): Result<LxProtocol.ScriptPlayResult> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: AttemptFailure) {
            Result.failure(e)
        } catch (e: CustomSourceException) {
            Result.failure(AttemptFailure(e, retryLowerQuality = true))
        } catch (e: Exception) {
            // 脚本/引擎的意外异常只废这一档尝试，不能中断多脚本回退；
            // Error（OOM 等）不吞，照样向上抛。
            Result.failure(
                AttemptFailure(
                    CustomSourceException(
                        "自定义源解析出错：${e.message ?: e.javaClass.simpleName}",
                    ),
                    retryLowerQuality = false,
                ),
            )
        }

    private suspend fun runScript(
        source: CustomSource,
        script: String,
        song: Song,
        code: String,
        qualityWord: String,
    ): LxProtocol.ScriptPlayResult = withContext(Dispatchers.Default) {
        // 播放解析协程跑在 Main（ExoMusicPlayer scope）：
        // 沙箱 close() 是同步等 native 关完（最坏 CLOSE_TIMEOUT 2 秒），留在调用线程就是冻 Main。
        val sandbox = QuickJsSandbox(script, source.meta, http)
        try {
            try {
                sandbox.initialize(requireDeclared = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CustomSourceException) {
                // 顶层跑不起来与音质无关，降档不会有不同结果
                throw AttemptFailure(e, retryLowerQuality = false)
            }
            val raw = try {
                sandbox.dispatchMusicUrl(
                    LxProtocol.requestEnvelopeJson(song, code, qualityWord),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: CustomSourceException) {
                // 超时（解析等不到直链/脚本死循环被中断）降档同样等不到；
                // 脚本明确报错则可能是该档无资源，降档继续试。
                val timedOut = e.message?.contains("超时") == true
                throw AttemptFailure(e, retryLowerQuality = !timedOut)
            }
            // shim 对象整体交回、宿主逐字段容错拆（只强制 url 合法字符串，
            // ekey/headers/expires 类型错只忽略该字段）。
            val result = LxProtocol.parseScriptPlayResult(
                raw, System.currentTimeMillis(),
            )
            return@withContext result.copy(
                url = SandboxHttpPolicy.validateReturnedUrl(
                    LxProtocol.resolveReturnedUrl(result.url, sandbox.lastRequestUrl),
                ),
            )
        } finally {
            closeDetached(sandbox)
        }
    }


    override suspend fun lyric(song: Song): String? =
        runContentAction(song, "lyric") { raw, _ -> parseLyricResult(raw) }

    override suspend fun pic(song: Song): String? =
        runContentAction(song, "pic") { raw, base ->
            SandboxHttpPolicy.validateReturnedUrl(
                LxProtocol.resolveReturnedUrl(raw, base),
            )
        }

    /** lyric 结果两种形态：LRC 字符串，或 {lyric, tlyric, ...} 对象 */
    private fun parseLyricResult(raw: String): String? {
        val text = raw.trim()
        text.takeUnless { it.startsWith("{") }?.let { return it.takeIf { s -> s.isNotBlank() } }
        val obj = runCatching {
            Json.parseToJsonElement(text) as? JsonObject
        }.getOrNull() ?: return text.takeIf { it.isNotBlank() }
        return listOf("lyric", "lrc", "lxlyric")
            .firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            }
    }

    /** lyric/pic 串行试脚本：声明该动作且启用的才进，成功即停；全部失败返回 null 让上层继续自己的兜底链，
     * 不抛错堵路。总预算与 musicUrl 同一份，探活失败不判死（声明导入时已存）。 */
    private suspend fun runContentAction(
        song: Song,
        action: String,
        transform: (raw: String, baseUrl: String?) -> String?,
    ): String? {
        val code = LxProtocol.codeOf(song.source) ?: return null
        val candidates = store.sources.value.filter { source ->
            source.enabled && source.declaredSources.any {
                it.code == code && action in it.actions
            }
        }.take(MAX_ENABLED_SOURCES)
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.RESOLVE_TIMEOUT_MS
        for (source in candidates) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            remainingMs.takeIf { it <= 0 }?.let { return null }
            val script = runCatching { store.readScript(source.id) }.getOrNull()
                ?: continue
            val result = withTimeoutOrNull(remainingMs) {
                try {
                    Result.success(withContext(Dispatchers.Default) {
                        val sandbox = QuickJsSandbox(script, source.meta, http)
                        try {
                            sandbox.initialize(requireDeclared = false)
                            val raw = sandbox.dispatchAction(
                                LxProtocol.requestEnvelopeJson(
                                    song, code, qualityWord = "128k", action = action,
                                ),
                                action,
                            )
                            transform(raw, sandbox.lastRequestUrl)
                        } finally {
                            closeDetached(sandbox)
                        }
                    })
                } catch (e: CancellationException) {
                    // 超时由 withTimeoutOrNull 转 null，外部取消原样上抛，
                    // 不能被 runCatching 吞掉再误判成调用方取消
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result?.getOrNull()?.takeIf { it.isNotBlank() }?.let { value ->
                recordErrorQuietly(source.id, null)
                return value
            }
            result?.exceptionOrNull()?.let { error ->
                recordErrorQuietly(source.id, error.message)
            }
        }
        return null
    }

    /** 关沙箱走后台线程：close 同步等 native 关完（最坏 2 秒），留在预算协程里会让总预算在 close 期间到期、
     * 取消异常取代已拿到的直链——终端回了数据、播放器没收到。 */
    private fun closeDetached(sandbox: QuickJsSandbox) {
        Thread { runCatching { sandbox.close() } }
            .apply { isDaemon = true }
            .start()
    }

    /** 记错误是旁路动作：落盘失败不能把一次成功解析变成失败，也不能中断后续脚本的回退。取消不吞。 */
    private suspend fun recordErrorQuietly(id: String, message: String?) {
        try {
            store.recordError(id, message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 索引落盘失败时内存里的 lastError 也没更新，属可降级问题
        }
    }
}
