package com.yieyu.core.customsource

// ALLOW_QUICKJS：用户 2026-12-11 批准落雪式 JS 自定义源。
// 本文件是全仓唯一允许出现 QuickJS 的地方（preflight 红线认这个标记）：
// 引擎只在这里创建，脚本上下文只注入 LxShim 定义的 lx 对象与受限网络通道，
// 不暴露文件/账号 cookie/SharedPreferences/反射/Java 类。
// 其它 JS 引擎仍然禁止；内嵌网页仍只限官方登录页的既有标记。

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 一次脚本初始化的结果：声明能力 + 更新提示 + 脚本日志（给用户看） */
data class SandboxInitOutcome(
    val declaredSources: List<DeclaredSource>,
    val updateAlert: ScriptUpdateAlert?,
    val logs: List<String>,
)

/**
 * 一个脚本的一次性沙箱会话：新建引擎上下文 → 注入 shim → 跑脚本顶层 →
 * （可选）派发一次 musicUrl → 关闭。每次解析都新建会话，脚本之间、
 * 同一脚本的两次解析之间没有任何共享状态可串扰；代价是顶层代码每次
 * 重跑，这正是落雪脚本的预期模型（它们本就按次请求设计）。
 *
 * 线程模型：所有 evaluate 在本会话的专用单线程上串行；HTTP/定时器完成时
 * 在会话作用域里排队投递回调。
 *
 * 死循环：钉死的 quickjs-kt 1.0.0-alpha13 没有中断处理器（新版有，但与
 * 项目 Kotlin 2.0 不兼容，见 libs.versions.toml），native evaluate 一旦
 * 进入死循环，协程取消也停不下它。所以 evaluate 隔离在专用守护线程上，
 * 调用方超时即放弃等待、把该线程降到最低优先级并标记会话中毒（不再
 * close 引擎——close 会等 native 锁，同样挂死）；中毒线程会空转到进程
 * 结束，这是降级引擎的已知代价，全局中毒数有上限防 CPU 被逐个吃光。
 * 会话正常结束直接 close 整个上下文，不试图「修复」一个跑坏的脚本。
 */
class QuickJsSandbox(
    private val script: String,
    private val meta: ScriptMeta,
    private val http: SandboxHttpExecutor,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val engine: QuickJs = QuickJs.create(Dispatchers.Default)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // evaluate 专用单线程：既串行化引擎访问，也把可能的死循环隔离在
    // 一条可放弃的守护线程上，不拖住调用方和协程调度器。
    @Volatile private var evalThread: Thread? = null
    private val evalExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "quickjs-sandbox").apply {
            isDaemon = true
            evalThread = this
        }
    }
    private val evalDispatcher = evalExecutor.asCoroutineDispatcher()
    @Volatile private var poisoned = false
    private val requestSemaphore = Semaphore(SandboxLimits.MAX_CONCURRENT_REQUESTS)

    private val logs = mutableListOf<String>()
    private var initedData: JsonObject? = null
    private var updateAlert: ScriptUpdateAlert? = null
    private val resultDeferred = CompletableDeferred<JsonObject>()
    private var requestCount = 0
    private var pendingWork = 0
    private val timerJobs = mutableMapOf<Long, Job>()
    @Volatile private var closed = false

    init {
        if (poisonedEngines.get() >= MAX_POISONED_ENGINES) {
            runCatching { engine.close() }
            evalExecutor.shutdownNow()
            throw CustomSourceException(
                "自定义源沙箱多次执行超时，已暂停运行脚本以免占满 CPU，重启应用后恢复",
            )
        }
        engine.memoryLimit = SandboxLimits.MEMORY_LIMIT_BYTES
        engine.maxStackSize = SandboxLimits.MAX_STACK_BYTES
        bindHostFunctions()
    }

    /** 跑 shim + 脚本顶层，等 inited 声明；语法/运行时错误原样抛给调用方展示 */
    suspend fun initialize(): SandboxInitOutcome {
        evaluate(LxShim.script(scriptInfoJson()), "lx-shim.js")
        evaluate(script, "custom-source.js")
        awaitInited()
        val declared = LxProtocol.parseDeclaredSources(initedData)
        if (declared.none { it.supportsMusicUrl }) {
            throw CustomSourceException(
                "脚本没有声明可用的 musicUrl 音源" +
                    if (initedData == null) "（未调用 lx.send(inited)）" else "（inited 里没有 musicUrl 动作）",
            )
        }
        return SandboxInitOutcome(declared, updateAlert, logs.toList())
    }

    /** 派发一次 musicUrl 并等脚本交回直链（未校验，校验在 LxProtocol） */
    suspend fun dispatchMusicUrl(envelopeJson: String): String {
        evaluate("__lx_dispatch(${jsonStringLiteral(envelopeJson)})", "dispatch.js")
        val result = try {
            withTimeout(SandboxLimits.RESOLVE_TIMEOUT_MS) { resultDeferred.await() }
        } catch (e: TimeoutCancellationException) {
            throw CustomSourceException(
                "自定义源解析超时（${SandboxLimits.RESOLVE_TIMEOUT_MS / 1000} 秒未返回直链）",
            )
        }
        val ok = (result["ok"] as? JsonPrimitive)?.contentOrNull == "true"
        if (!ok) {
            val error = (result["error"] as? JsonPrimitive)?.contentOrNull
                ?: "脚本解析失败（未给出原因）"
            throw CustomSourceException("自定义源「${meta.name}」：$error")
        }
        return (result["value"] as? JsonPrimitive)?.contentOrNull
            ?: throw CustomSourceException("自定义源没有返回播放地址")
    }

    fun close() {
        if (closed) return
        closed = true
        sessionScope.cancel()
        if (poisoned) {
            // native evaluate 还在死循环里，engine.close() 会等引擎锁
            // 一起挂死——放弃引擎与线程（已降最低优先级）才是唯一出路。
            evalExecutor.shutdownNow()
            return
        }
        // 关闭排队在 evaluate 线程上：前面有未完的 evaluate 就等它结束
        // 再关，调用方永不被 native 锁拖住；真死循环则关闭任务永不执行，
        // 与中毒放弃等价。
        evalExecutor.execute { runCatching { engine.close() } }
        evalExecutor.shutdown()
    }

    // ---------------------------------------------------------------- 宿主绑定

    private fun bindHostFunctions() {
        engine.function("__host_send") { args ->
            onScriptSend(args.firstOrNull() as? String)
            Unit
        }
        engine.function("__host_request") { args ->
            val id = (args.getOrNull(0) as? Number)?.toLong() ?: -1L
            onScriptRequest(id, args.getOrNull(1) as? String)
            Unit
        }
        engine.function("__host_result") { args ->
            val payload = parseObject(args.firstOrNull() as? String)
            if (payload != null && !resultDeferred.isCompleted) resultDeferred.complete(payload)
            Unit
        }
        engine.function("__host_crypto") { args ->
            try {
                HostCrypto.handle(args.firstOrNull() as? String ?: "{}")
            } catch (e: CustomSourceException) {
                buildJsonObject { put("error", e.message ?: "工具调用失败") }.toString()
            }
        }
        engine.function("__host_log") { args ->
            val level = args.getOrNull(0) as? String ?: "log"
            val text = (args.getOrNull(1) as? String).orEmpty()
                .take(SandboxLimits.MAX_LOG_CHARS)
            synchronized(logs) {
                if (logs.size < SandboxLimits.MAX_LOG_LINES) logs += "[$level] $text"
            }
            Unit
        }
        engine.function("__host_timer") { args ->
            val id = (args.getOrNull(0) as? Number)?.toLong() ?: -1L
            val delayMs = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
            onScriptTimer(id, delayMs)
            Unit
        }
        engine.function("__host_cancel_timer") { args ->
            val id = (args.getOrNull(0) as? Number)?.toLong() ?: -1L
            synchronized(timerJobs) { timerJobs.remove(id)?.cancel() }
            Unit
        }
    }

    private fun onScriptSend(payloadJson: String?) {
        val payload = parseObject(payloadJson) ?: return
        val event = (payload["event"] as? JsonPrimitive)?.contentOrNull ?: return
        val data = payload["data"] as? JsonObject ?: return
        when (event) {
            "inited" -> if (initedData == null) initedData = data
            "updateAlert" -> updateAlert = ScriptUpdateAlert(
                log = (data["log"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                updateUrl = (data["updateUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }
    }

    private fun onScriptRequest(id: Long, payloadJson: String?) {
        val payload = parseObject(payloadJson)
        if (payload == null) {
            deliver(id, errorPayload("请求参数不是合法 JSON"))
            return
        }
        synchronized(this) {
            requestCount++
            if (requestCount > SandboxLimits.MAX_REQUESTS_PER_SESSION) {
                deliver(id, errorPayload("脚本单次解析的请求数超过沙箱上限"))
                return
            }
            pendingWork++
        }
        sessionScope.launch {
            try {
                val response = requestSemaphore.withPermit {
                    http.execute(parseRequest(payload))
                }
                deliver(id, buildJsonObject {
                    putJsonObject("response") {
                        put("statusCode", response.statusCode)
                        put("statusMessage", response.statusMessage)
                        putJsonObject("headers") {
                            response.headers.forEach { (name, value) -> put(name, value) }
                        }
                        put("bodyText", response.bodyText)
                        response.bodyBase64?.let { put("bodyBase64", it) }
                    }
                }.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deliver(id, errorPayload(e.message ?: "脚本请求失败"))
            } finally {
                synchronized(this@QuickJsSandbox) { pendingWork-- }
            }
        }
    }

    private fun onScriptTimer(id: Long, delayMs: Long) {
        synchronized(timerJobs) {
            if (timerJobs.size >= SandboxLimits.MAX_TIMERS && id !in timerJobs) return
            timerJobs.remove(id)?.cancel()
            synchronized(this) { pendingWork++ }
            timerJobs[id] = sessionScope.launch {
                try {
                    delay(delayMs.coerceIn(0L, SandboxLimits.MAX_TIMER_DELAY_MS))
                    evaluate("__lx_timer($id)", "timer.js")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!resultDeferred.isCompleted) {
                        resultDeferred.complete(
                            buildJsonObject {
                                put("ok", false)
                                put("error", e.message ?: "脚本定时器回调出错")
                            },
                        )
                    }
                } finally {
                    synchronized(timerJobs) { timerJobs.remove(id) }
                    synchronized(this@QuickJsSandbox) { pendingWork-- }
                }
            }
        }
    }

    private fun deliver(id: Long, payloadJson: String) {
        sessionScope.launch {
            try {
                evaluate("__lx_deliver($id, ${jsonStringLiteral(payloadJson)})", "deliver.js")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 回调里抛错：若还在等结果，把它变成解析失败而不是静默挂死
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(
                        buildJsonObject {
                            put("ok", false)
                            put("error", e.message ?: "脚本回调出错")
                        },
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- 引擎执行

    private suspend fun evaluate(code: String, filename: String) {
        if (poisoned || closed) {
            throw CustomSourceException("脚本执行超时被沙箱中断（可能陷入死循环）")
        }
        val done = sessionScope.async(evalDispatcher) {
            engine.evaluate<Unit>(code, filename = filename)
        }
        try {
            withTimeoutOrNull(SandboxLimits.EVALUATE_TIMEOUT_MS) { done.await() }
                ?: run {
                    // native 层停不下来：标记中毒、降线程优先级、放弃等待。
                    poisoned = true
                    poisonedEngines.incrementAndGet()
                    evalThread?.priority = Thread.MIN_PRIORITY
                    throw CustomSourceException("脚本执行超时被沙箱中断（可能陷入死循环）")
                }
        } catch (e: QuickJsException) {
            throw CustomSourceException(formatScriptError(e))
        }
    }

    private fun formatScriptError(e: QuickJsException): String {
        // alpha13 的异常只有 message（可能带 JS 栈），行号从栈文本里取。
        val raw = e.message.orEmpty()
        val line = SCRIPT_LOCATION.find(raw)?.groupValues?.get(1)
        val where = line?.let { "（第 $it 行）" }.orEmpty()
        val message = raw.lineSequence().firstOrNull { it.isNotBlank() }?.take(300)
            ?: "脚本执行出错"
        return "脚本错误$where：$message"
    }

    /**
     * 等 inited：脚本可能先发请求拿配置再声明。没有待办工作时短暂宽限后
     * 就判定未声明，不让导入/解析干等满超时。
     */
    private suspend fun awaitInited() {
        val startedAt = System.currentTimeMillis()
        while (initedData == null) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed > SandboxLimits.INIT_TIMEOUT_MS) return
            val pending = synchronized(this) { pendingWork }
            if (pending == 0 && elapsed > INIT_GRACE_MS) return
            delay(50L)
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun scriptInfoJson(): String = buildJsonObject {
        put("name", meta.name)
        put("description", meta.description)
        put("version", meta.version)
        put("author", meta.author)
        put("homepage", meta.homepage)
        put("rawScript", script)
    }.toString()

    private fun parseObject(text: String?): JsonObject? =
        text?.let { runCatching { json.parseToJsonElement(it) as JsonObject }.getOrNull() }

    private fun parseRequest(payload: JsonObject): SandboxRequest {
        val headers = (payload["headers"] as? JsonObject)?.entries
            ?.mapNotNull { (name, value) ->
                (value as? JsonPrimitive)?.contentOrNull?.let { name to it }
            }?.toMap()
            ?: emptyMap()
        return SandboxRequest(
            url = (payload["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            method = (payload["method"] as? JsonPrimitive)?.contentOrNull ?: "GET",
            headers = headers,
            body = (payload["body"] as? JsonPrimitive)?.contentOrNull,
            bodyBase64 = (payload["bodyBase64"] as? JsonPrimitive)?.contentOrNull == "true",
            timeoutMs = (payload["timeoutMs"] as? JsonPrimitive)?.contentOrNull
                ?.toLongOrNull()?.takeIf { it > 0 }
                ?: SandboxLimits.DEFAULT_REQUEST_TIMEOUT_MS,
        )
    }

    private fun errorPayload(message: String): String =
        buildJsonObject { put("error", message) }.toString()

    /** 把任意文本安全地嵌进 JS 代码：JSON 字符串字面量即合法 JS 字符串 */
    private fun jsonStringLiteral(text: String): String = JsonPrimitive(text).toString()

    private companion object {
        const val INIT_GRACE_MS = 800L

        /** 死循环放弃的引擎上限：再多就暂停沙箱，防空转线程吃光 CPU */
        const val MAX_POISONED_ENGINES = 4
        val poisonedEngines = AtomicInteger(0)
        val SCRIPT_LOCATION = Regex("""\.js:(\d+)""")
    }
}
