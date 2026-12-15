package com.yieyu.core.customsource

// ALLOW_QUICKJS：用户 2026-12-11 批准落雪式 JS 自定义源。

import com.dokar.quickjs.QuickJs
import com.yieyu.core.domain.util.TextScan
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 一次脚本初始化的结果：声明能力 + 更新提示 + 脚本日志（给用户看） */
data class SandboxInitOutcome(
    val declaredSources: List<DeclaredSource>,
    val updateAlert: ScriptUpdateAlert?,
    val logs: List<String>,
)

/** 一个脚本的一次性沙箱会话：新建引擎上下文 → 注入 shim → 跑脚本顶层 →（可选）派发一次
 * musicUrl → 关闭。 */
class QuickJsSandbox(
    private val script: String,
    private val meta: ScriptMeta,
    private val http: SandboxHttpExecutor,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // 引擎延迟到 initialize() 拿到全局门后才建（见类文档）；close 前非空
    @Volatile private var engine: QuickJs? = null
    private val gateHeld = AtomicBoolean(false)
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
    private val poisoned = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val initStarted = AtomicBoolean(false)
    @Volatile private var initialized = false
    private val dispatchStarted = AtomicBoolean(false)
    private val requestSemaphore = Semaphore(SandboxLimits.MAX_CONCURRENT_REQUESTS)

    private val logs = mutableListOf<String>()
    @Volatile private var initedData: JsonObject? = null
    // 探活诊断：脚本到底走到哪一步了（注册了 handler 没有、inited 形态
    // 对不对），失败文案靠它们点名断点，而不是笼统「没有声明」
    @Volatile private var handlerRegistered = false
    @Volatile private var sendShapeError: String? = null
    // 脚本 inited 里自报的失败（status=false 的 msg）：探活文案点名它，
    // 比如本地网关没开时脚本探活失败，不再笼统报「没有声明」
    @Volatile private var initStatusMessage: String? = null
    /** 脚本最后一次请求的地址：它交回相对代理路径时按这个基准解析（与网关通道同一口径）。基准本身过过请求准入策略，
     * 解析出的绝对地址再过形态校验+元数据封禁，安全边界不放松。 */
    @Volatile var lastRequestUrl: String? = null
        private set
    @Volatile private var updateAlert: ScriptUpdateAlert? = null
    // 后台请求/定时器回调里未捕获的错误：只记录供超时文案点名，绝不直接判 musicUrl 失败——
    // handler 的 Promise 才是权威结果，一个与本次解析无关的后台回调抛错不该把正常解析打死
    @Volatile private var lastCallbackError: String? = null
    private val resultDeferred = CompletableDeferred<JsonObject>()
    private var requestCount = 0
    private var pendingWork = 0
    private val timerJobs = mutableMapOf<Long, Job>()
    private val requestJobs = mutableMapOf<Long, Job>()

    /** 中毒标记只生效一次：同一引擎的连环超时只占一个全局名额 */
    private fun markPoisoned() {
        poisoned.compareAndSet(false, true).takeIf { it }?.let {
            poisonedEngines.incrementAndGet()
            evalThread?.priority = Thread.MIN_PRIORITY
        }
    }

    private fun createEngine(): QuickJs {
        poisonedEngines.get().takeIf { it >= MAX_POISONED_ENGINES }?.let {
            throw CustomSourceException(
                "自定义源沙箱多次执行超时，已暂停运行脚本以免占满 CPU，重启应用后恢复",
            )
        }
        val created = try {
            QuickJs.create(Dispatchers.Default)
        } catch (e: LinkageError) {
            // release 专属高发：R8 keep 写错包名 / ABI 缺 .so / 16KB 页
            // 对齐都会在这里以 UnsatisfiedLinkError 出现，点名阶段与类名
            throw CustomSourceException(
                "脚本引擎创建失败（native 库加载，${e.javaClass.simpleName}）：" +
                    (e.message ?: "未能加载 QuickJS native 库"),
            )
        } catch (e: QuickJsException) {
            throw CustomSourceException("脚本引擎创建失败：${e.message ?: "引擎初始化出错"}")
        }
        return try {
            created.memoryLimit = SandboxLimits.MEMORY_LIMIT_BYTES
            created.maxStackSize = SandboxLimits.MAX_STACK_BYTES
            bindHostFunctions(created)
            created
        } catch (e: Throwable) {
            // 绑定中途失败也要关掉已建的引擎：泄漏一个没 close 的引擎
            // 会让它的 releaseGlobals 永远不跑、native 上下文白占内存
            runCatching { created.close() }
            throw e
        }
    }

    /** 跑 shim + 脚本顶层，等 inited 声明；语法/运行时错误原样抛给调用方展示。 */
    suspend fun initialize(requireDeclared: Boolean = true): SandboxInitOutcome {
        initStarted.compareAndSet(false, true).takeUnless { it }?.let {
            throw CustomSourceException("脚本沙箱会话只能初始化一次")
        }
        engineGate.lock()
        gateHeld.set(true)
        // INIT_TIMEOUT 是探活总预算（顶层 + 等 inited），不是等 inited 一段的预算；以前两段各算各的，
        // 最坏能占门 35 秒堵住所有解析。排队等门的时长不算脚本的账，拿到门才开始计时。
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.INIT_TIMEOUT_MS
        try {
            closed.get().takeIf { it }?.let {
                // close 先于 initialize 完成：门是刚拿的、没人会替我们放，
                // 这里必须自己放，否则全局引擎门泄漏成死锁
                releaseGate()
                throw CustomSourceException("脚本沙箱已关闭")
            }
            engine = createEngine()
            evaluate(LxShim.script(scriptInfoJson()), "lx-shim.js")
            evaluate(script, "custom-source.js")
            awaitInited(deadlineMs)
            closed.get().takeIf { it }?.let {
                throw CustomSourceException("脚本沙箱已关闭")
            }
            val declared = LxProtocol.parseDeclaredSources(initedData)
            declared.takeIf {
                it.none { source -> source.supportsMusicUrl } &&
                    (requireDeclared || !handlerRegistered)
            }?.let {
                throw CustomSourceException(initFailureMessage(declared))
            }
            initialized = true
            return SandboxInitOutcome(
                declared,
                updateAlert,
                synchronized(logs) { logs.toList() },
            )
        } catch (e: Throwable) {
            // 初始化失败不占门：同步收尾引擎并放门，调用方 finally 的
            // close() 变成空操作。取消也走这里，门不能被取消泄漏。
            close()
            throw e
        }
    }

    private fun releaseGate() {
        gateHeld.compareAndSet(true, false).takeIf { it }?.let {
            engineGate.unlock()
        }
    }

    /** 探活失败文案：点名断在哪一步。 */
    private fun initFailureMessage(declared: List<DeclaredSource>): String {
        val reason = when {
            initStatusMessage != null ->
                "脚本自报初始化失败：$initStatusMessage" +
                    "（依赖本地网关的脚本先确认网关开着）"
            sendShapeError != null -> "脚本 send 的数据形态不对：$sendShapeError"
            initedData == null && !handlerRegistered ->
                "脚本顶层跑完了，但既没注册 lx.on('request') 也没发送 inited" +
                    "（可能不是落雪格式脚本，或顶层提前 return/被环境判断挡下）"
            initedData == null ->
                "脚本已注册 lx.on('request')，但一直没发送 lx.send(inited) 声明" +
                    "（可能在等一个没回来的请求，或初始化逻辑中途放弃）"
            declared.isEmpty() ->
                "脚本发送了 inited，但 sources 里没有可识别的平台声明"
            else -> "脚本声明了平台（" + declared.joinToString("、") { d ->
                d.code + (d.actions.takeIf { it.isNotEmpty() }
                    ?.let { "（actions: ${it.joinToString("/")}）" } ?: "（无 actions）")
            } + "），但没有一个声明 musicUrl 动作"
        }
        val logTail = synchronized(logs) { logs.takeLast(3) }
        return "导入探活失败：$reason" +
            logTail.takeIf { it.isNotEmpty() }
                ?.let { "。脚本日志：${it.joinToString("；")}" }.orEmpty()
    }

    /** 派发一次 musicUrl 并等脚本交回直链（未校验，校验在 LxProtocol） */
    suspend fun dispatchMusicUrl(envelopeJson: String): String =
        dispatchAction(envelopeJson, "musicUrl")

    /** 派发一次动作（musicUrl/lyric/pic）并等脚本交回字符串结果：
     * lyric 的对象形态（{lyric,tlyric}）由 shim 序列化成 JSON 字符串，宿主再拆。 */
    suspend fun dispatchAction(envelopeJson: String, action: String): String {
        initialized.takeUnless { it }?.let {
            throw CustomSourceException("脚本沙箱尚未初始化完成，不能派发 $action")
        }
        dispatchStarted.compareAndSet(false, true).takeUnless { it }?.let {
            throw CustomSourceException("脚本沙箱会话只能派发一次动作")
        }
        // RESOLVE_TIMEOUT 是派发总预算（含派发 evaluate 本身的排队/执行）
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.RESOLVE_TIMEOUT_MS
        evaluate("__lx_dispatch(${jsonStringLiteral(envelopeJson)})", "dispatch.js")
        val result = awaitResult(deadlineMs)
        val ok = (result["ok"] as? JsonPrimitive)?.contentOrNull == "true"
        ok.takeUnless { it }?.let {
            val error = (result["error"] as? JsonPrimitive)?.contentOrNull
                ?: "脚本解析失败（未给出原因）"
            throw CustomSourceException("自定义源「${meta.name}」：${error.take(500)}")
        }
        return (result["value"] as? JsonPrimitive)?.contentOrNull
            ?: throw CustomSourceException("自定义源没有返回 $action 结果")
    }

    /** 在派发总预算内等脚本交回结果；预算耗尽与等待超时同一种文案 */
    private suspend fun awaitResult(deadlineMs: Long): JsonObject {
        val remainingMs = deadlineMs - System.currentTimeMillis()
        remainingMs.takeIf { it <= 0 }?.let { throw resolveTimeout() }
        return try {
            withTimeout(remainingMs) { resultDeferred.await() }
        } catch (e: TimeoutCancellationException) {
            throw resolveTimeout()
        }
    }

    private fun resolveTimeout(): CustomSourceException {
        val callbackHint = lastCallbackError?.let { "；脚本回调曾出错：$it" }.orEmpty()
        return CustomSourceException(
            "自定义源解析超时（${SandboxLimits.RESOLVE_TIMEOUT_MS / 1000} 秒未返回直链）$callbackHint",
        )
    }

    fun close() {
        closed.compareAndSet(false, true).takeUnless { it }?.let { return }
        sessionScope.cancel()
        // 并发 close 时让正在等结果的 dispatch 立刻失败，
        // 而不是干等到解析总超时
        (dispatchStarted.get() && !resultDeferred.isCompleted)
            .takeIf { it }?.let {
            resultDeferred.complete(
                buildJsonObject {
                    put("ok", false)
                    put("error", "脚本沙箱已关闭")
                },
            )
        }
        try {
            val current = engine
            engine = null
            // 已按中毒放弃的引擎绝不能再 close：迟到的 releaseGlobals
            // 会清掉下一个引擎的 JavaVM 缓存（见类文档）
            current?.takeUnless { poisoned.get() }?.let(::closeEngineAndWait)
            evalExecutor.shutdownNow()
        } finally {
            releaseGate()
        }
    }

    /** 同步等 native 真关完才返回（调用方随后才放门）：alpha13 的 close 会清全局 JavaVM 缓存，
     * 异步关闭一旦落到下一个引擎创建之后，下一个引擎的宿主回调就全断。 */
    private fun closeEngineAndWait(current: QuickJs) {
        val closing = evalExecutor.submit {
            poisoned.get().takeUnless { it }?.let {
                runCatching { current.close() }.onFailure { markPoisoned() }
            }
        }
        awaitClosing(closing)
    }

    /** 等待期间被中断也不能提前返回（调用方随即放门）：close 任务可能正在 native 里跑，放门后下一个引擎建好、
     * 这边迟到的 releaseGlobals 就会清掉它的 JavaVM 缓存。 */
    private fun awaitClosing(closing: java.util.concurrent.Future<*>) {
        var interrupted = false
        val waitDeadline = System.currentTimeMillis() + CLOSE_TIMEOUT_MS
        var remaining = waitDeadline - System.currentTimeMillis()
        while (remaining > 0) {
            try {
                closing.get(remaining, TimeUnit.MILLISECONDS)
                break
            } catch (e: TimeoutException) {
                markPoisoned()
                break
            } catch (e: InterruptedException) {
                interrupted = true
            }
            remaining = waitDeadline - System.currentTimeMillis()
        }
        // 中断重试把预算耗完（或一开始就没预算）：close 没等到，毒化
        remaining.takeIf { it <= 0 }?.let { markPoisoned() }
        interrupted.takeIf { it }?.let { Thread.currentThread().interrupt() }
    }

    // ---------------------------------------------------------------- 宿主绑定

    /** 宿主桥入参提取：脚本传什么形态都不能让桥本身抛错，缺失/异形一律缺省 */
    private fun Array<*>.longArg(index: Int, default: Long = -1L): Long =
        (getOrNull(index) as? Number)?.toLong() ?: default

    private fun Array<*>.stringArg(index: Int): String? = getOrNull(index) as? String

    /** 全部宿主绑定（只有这 8 条 function，无 define/property/asyncFunction，
     * 故无 Promise resolve 值跨桥；回调投递走 evaluate 字符串）。 */
    private fun bindHostFunctions(engine: QuickJs) {
        engine.function<Any?>("__host_send") { args ->
            onScriptSend(args.stringArg(0))
            null
        }
        engine.function<Any?>("__host_request") { args ->
            onScriptRequest(args.longArg(0), args.stringArg(1))
            null
        }
        engine.function<Any?>("__host_cancel_request") { args ->
            synchronized(requestJobs) { requestJobs[args.longArg(0)] }?.cancel()
            null
        }
        engine.function<Any?>("__host_result") { args ->
            onScriptResult(args.stringArg(0))
            null
        }
        engine.function<String>("__host_crypto") { args ->
            try {
                HostCrypto.handle(args.firstOrNull() as? String ?: "{}")
            } catch (e: CustomSourceException) {
                buildJsonObject { put("error", e.message ?: "工具调用失败") }.toString()
            }
        }
        engine.function<Any?>("__host_log") { args ->
            val level = args.getOrNull(0) as? String ?: "log"
            val text = (args.getOrNull(1) as? String).orEmpty()
                .take(SandboxLimits.MAX_LOG_CHARS)
            synchronized(logs) {
                logs.takeIf { it.size < SandboxLimits.MAX_LOG_LINES }
                    ?.add("[$level] $text")
            }
            null
        }
        engine.function<Boolean>("__host_timer") { args ->
            // 返回是否接受：超限时 shim 同步抛错给脚本，而不是静默丢弃
            onScriptTimer(args.longArg(0), args.longArg(1, default = 0L))
        }
        engine.function<Any?>("__host_cancel_timer") { args ->
            synchronized(timerJobs) { timerJobs[args.longArg(0)] }?.cancel()
            null
        }
    }

    /** 脚本交回的解析结果：超限/非对象/重复交回一律静默丢弃，首份获胜 */
    private fun onScriptResult(payloadText: String?) {
        val payload = payloadText
            ?.takeIf { it.length <= MAX_RESULT_CHARS }
            ?.let(::parseObject)
            ?: return
        resultDeferred.isCompleted.takeUnless { it }
            ?.let { resultDeferred.complete(payload) }
    }

    private fun onScriptSend(payloadJson: String?) {
        val payloadText = payloadJson?.takeIf { it.length <= MAX_SEND_CHARS }
            ?: run {
                payloadJson?.let { sendShapeError = "send 数据过大，已拒绝" }
                return
            }
        val payload = parseObject(payloadText) ?: return
        val event = (payload["event"] as? JsonPrimitive)?.contentOrNull ?: return
        val data = payload["data"] as? JsonObject
        // 事件分发表：未知事件静默忽略（脚本伪造也只影响诊断文案）；
        // data 形态校验在各事件处理器里，handlerRegistered 不看 data。
        when (event) {
            "__handlerRegistered" -> handlerRegistered = true
            "inited" -> onScriptInited(data)
            "updateAlert" -> data?.let {
                updateAlert = ScriptUpdateAlert(
                    log = (it["log"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(2_000),
                    updateUrl = (it["updateUrl"] as? JsonPrimitive)?.contentOrNull
                        .orEmpty().take(2_048),
                )
            }
        }
    }

    private fun onScriptInited(data: JsonObject?) {
        // data 不是对象（传了字符串/数组/null）或缺 sources：记下形态，
        // 探活失败时点名，而不是静默丢弃后报「未发送 inited」
        when {
            data == null ->
                sendShapeError = "inited 的 data 不是对象（应为 { sources: {...} }）"
            data["sources"] !is JsonObject -> {
                sendShapeError = "inited 里缺少 sources 对象（应为 { sources: { wy: {...} } }）"
                initStatusMessageOf(data)?.let { initStatusMessage = it }
            }
            else -> {
                // 后发的 inited 是脚本对声明的修正，以最新一份为准；
                // 以前首份获胜，先发空声明再补发的脚本会被误杀
                initedData = data
                sendShapeError = null
                initStatusMessage = initStatusMessageOf(data)
            }
        }
    }

    /** 脚本自报 status=false 时的失败原因；未自报失败为 null */
    private fun initStatusMessageOf(data: JsonObject): String? =
        (data["status"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it == "false" }
            ?.let {
                (data["msg"] as? JsonPrimitive)?.contentOrNull?.take(300)
                    ?: "脚本未给出原因"
            }

    /** pendingWork 记账的唯一入口：启动前 +1，Job 完成（包括启动前被取消）时经
     * invokeOnCompletion -1 并摘掉登记。 */
    private fun trackJob(
        registry: MutableMap<Long, Job>,
        id: Long,
        job: Job,
    ) {
        synchronized(registry) { registry[id] = job }
        job.invokeOnCompletion {
            synchronized(registry) {
                registry[id].takeIf { it === job }
                    ?.let { registry.remove(id) }
            }
            synchronized(this) { pendingWork-- }
        }
    }

    private fun onScriptRequest(id: Long, payloadJson: String?) {
        (closed.get() || poisoned.get()).takeIf { it }?.let { return }
        val payload = payloadJson
            ?.takeIf { it.length <= MAX_REQUEST_CHARS }
            ?.let(::parseObject)
        val overLimit = synchronized(this) {
            requestCount++
            requestCount > SandboxLimits.MAX_REQUESTS_PER_SESSION
        }
        synchronized(this) { pendingWork++ }
        val job = sessionScope.launch {
            when {
                payload == null -> deliver(id, errorPayload(requestShapeError(payloadJson)))
                overLimit -> deliver(id, errorPayload("脚本单次解析的请求数超过沙箱上限"))
                else -> executeAndDeliver(id, payload)
            }
        }
        trackJob(requestJobs, id, job)
    }

    private fun requestShapeError(payloadJson: String?): String = when {
        payloadJson != null && payloadJson.length > MAX_REQUEST_CHARS -> "请求参数过大，已拒绝"
        else -> "请求参数不是合法 JSON"
    }

    /** 执行请求并等回调真正投递进脚本（回调里可能 send inited 或再发下一个请求）才返回，
     * pendingWork 随 Job 结束才减：以前 deliver 只是 launch 就立刻减。 */
    private suspend fun executeAndDeliver(id: Long, payload: JsonObject) {
        try {
            val request = parseRequest(payload)
            lastRequestUrl = request.url
            val response = requestSemaphore.withPermit {
                http.execute(request)
            }
            deliver(id, responsePayload(response))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            deliver(id, errorPayload(e.message ?: "脚本请求失败"))
        }
    }

    private fun responsePayload(response: SandboxResponse): String = buildJsonObject {
        putJsonObject("response") {
            put("statusCode", response.statusCode)
            put("statusMessage", response.statusMessage)
            putJsonObject("headers") {
                response.headers.forEach { (name, value) -> put(name, value) }
            }
            put("bodyText", response.bodyText)
            response.bodyBase64?.let { put("bodyBase64", it) }
        }
    }.toString()

    /** 返回是否接受该定时器；超限返回 false，shim 同步抛错给脚本 */
    private fun onScriptTimer(id: Long, delayMs: Long): Boolean {
        (closed.get() || poisoned.get()).takeIf { it }?.let { return false }
        synchronized(timerJobs) {
            timerJobs.size >= SandboxLimits.MAX_TIMERS && id !in timerJobs
        }.takeIf { it }?.let { return false }
        // interval 重装是同一个 id：旧 Job 就是当前正在投递回调的那个，
        // 取消它会把正在跑的 evaluate 协程打断。
        synchronized(this) { pendingWork++ }
        val job = sessionScope.launch {
            try {
                delay(delayMs.coerceIn(0L, SandboxLimits.MAX_TIMER_DELAY_MS))
                evaluate("__lx_timer($id)", "timer.js")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                noteCallbackError(e)
            }
        }
        trackJob(timerJobs, id, job)
        return true
    }

    private fun noteCallbackError(e: Exception) {
        lastCallbackError = (e.message ?: "脚本回调出错").take(300)
        (initedData == null && sendShapeError == null).takeIf { it }?.let {
            sendShapeError = "脚本回调里出错：${e.message ?: "未知错误"}"
        }
    }

    /** 把请求结果投递进脚本并等回调跑完（pendingWork 的计数靠这个顺序） */
    private suspend fun deliver(id: Long, payloadJson: String) {
        try {
            evaluate("__lx_deliver($id, ${jsonStringLiteral(payloadJson)})", "deliver.js")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 回调里抛错只记录：handler 的 Promise 才是解析结果的权威，
            // 后台请求回调抛错不该直接判 musicUrl 失败（见 lastCallbackError）
            noteCallbackError(e)
        }
    }

    // ---------------------------------------------------------------- 引擎执行

    private suspend fun evaluate(code: String, filename: String) {
        poisoned.get().takeIf { it }?.let {
            throw CustomSourceException("脚本执行超时被沙箱中断（可能陷入死循环）")
        }
        closed.get().takeIf { it }?.let {
            throw CustomSourceException("脚本沙箱已关闭，回调不再投递")
        }
        val current = engine
            ?: throw CustomSourceException("脚本沙箱尚未初始化")
        val started = CompletableDeferred<Unit>()
        val done = sessionScope.async(evalDispatcher) {
            // 排队期间会话可能已中毒/关闭：绝不在已放弃的引擎上再跑
            // 脚本代码（全局 JavaVM 缓存可能已属于下一个引擎）
            (poisoned.get() || closed.get()).takeIf { it }?.let {
                throw CustomSourceException("脚本沙箱已关闭，回调不再投递")
            }
            started.complete(Unit)
            // 必须用 Any? 接返回值：脚本顶层尾表达式可以是任何东西（lx.send 返回 Promise、
            // 定时器回调返回字符串……）。
            current.evaluate<Any?>(code, filename = filename)
            // 显式返回 Unit：evaluate 的结果可以是 null（shim 顶层就返回 null），
            // 若让 async 直接透传 Any?。
            Unit
        }
        try {
            awaitEvalStart(started, done)
            done.isCompleted.takeIf { it }?.let {
                done.await()
                return
            }
            withTimeoutOrNull(SandboxLimits.EVALUATE_TIMEOUT_MS) { done.await() }
                ?: run {
                    // native 层停不下来：标记中毒、降线程优先级、放弃等待。
                    markPoisoned()
                    throw CustomSourceException(
                        "脚本执行超时被沙箱中断（${stageOf(filename)}超过 " +
                            "${SandboxLimits.EVALUATE_TIMEOUT_MS / 1000} 秒，可能陷入死循环）",
                    )
                }
        } catch (e: QuickJsException) {
            throw CustomSourceException(formatScriptError(e, filename))
        }
    }

    /** 等 evaluate 真正开始执行：超时从执行起算，排队不算。排队期间中毒/关闭则直接放弃等待，
     * 不重复计中毒名额。 */
    private suspend fun awaitEvalStart(
        started: CompletableDeferred<Unit>,
        done: Deferred<*>,
    ) {
        while (!started.isCompleted && !done.isCompleted) {
            (poisoned.get() || closed.get()).takeIf { it }?.let {
                throw CustomSourceException("脚本沙箱已关闭，回调不再投递")
            }
            withTimeoutOrNull(QUEUE_POLL_MS) { started.await() }
        }
    }

    /** evaluate 的阶段名：错误文案要说清断在顶层/回调/派发哪一步 */
    private fun stageOf(filename: String): String = STAGE_NAMES[filename] ?: "脚本执行"

    private fun formatScriptError(e: QuickJsException, filename: String): String {
        // alpha13 的异常只有 message（可能带 JS 栈），行号从栈文本里取。
        val raw = e.message.orEmpty()
        val line = TextScan.digitsAfter(raw, ".js:")
        val where = line?.let { "，第 $it 行" }.orEmpty()
        val message = raw.lineSequence().firstOrNull { it.isNotBlank() }?.take(300)
            ?: "脚本执行出错"
        return "脚本错误（${stageOf(filename)}$where）：$message"
    }

    /** 等 inited：脚本可能先发请求/挂定时器拿配置再声明。没有待办工作时短暂宽限后就判定未声明，
     * 不让导入/解析干等满总预算。 */
    private suspend fun awaitInited(deadlineMs: Long) {
        val graceDeadline = System.currentTimeMillis() + INIT_GRACE_MS
        while (initedData == null) {
            closed.get().takeIf { it }?.let { return }
            val now = System.currentTimeMillis()
            now.takeIf { it >= deadlineMs }?.let { return }
            val pending = synchronized(this) { pendingWork }
            (pending == 0 && now >= graceDeadline).takeIf { it }
                ?.let { return }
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
        val headerEntries = (payload["headers"] as? JsonObject)?.entries.orEmpty()
        headerEntries.size.takeIf { it > MAX_REQUEST_HEADERS }?.let {
            throw CustomSourceException("脚本请求头太多，已拒绝")
        }
        val headers = headerEntries
            .mapNotNull { (name, value) ->
                (value as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { name.length <= 256 && it.length <= 8_192 }
                    ?.let { name to it }
            }.toMap()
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
        /** 进程内同时只允许一个存活引擎（alpha13 全局 JavaVM 缓存所限） */
        val engineGate = Mutex()

        const val INIT_GRACE_MS = 800L
        const val CLOSE_TIMEOUT_MS = 2_000L
        const val QUEUE_POLL_MS = 25L

        // 宿主桥入参上限：声明/结果本就很小，请求体上限 512KB 的
        // base64 约 700KB，2MB 之外必是脚本在灌数据
        const val MAX_SEND_CHARS = 256 * 1024
        const val MAX_RESULT_CHARS = 512 * 1024 // lyric 对象形态可达数百 KB，仍封顶防灌数据
        const val MAX_REQUEST_CHARS = 2 * 1024 * 1024
        const val MAX_REQUEST_HEADERS = 100

        /** 死循环放弃的引擎上限：再多就暂停沙箱，防空转线程吃光 CPU */
        const val MAX_POISONED_ENGINES = 4
        val poisonedEngines = AtomicInteger(0)

        val STAGE_NAMES = mapOf(
            "lx-shim.js" to "沙箱兼容层初始化",
            "custom-source.js" to "脚本顶层执行",
            "dispatch.js" to "musicUrl 派发",
            "deliver.js" to "请求回调",
            "timer.js" to "定时器回调",
        )
    }
}
