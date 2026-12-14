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

/**
 * 一个脚本的一次性沙箱会话：新建引擎上下文 → 注入 shim → 跑脚本顶层 →
 * （可选）派发一次 musicUrl → 关闭。每次解析都新建会话，脚本之间、
 * 同一脚本的两次解析之间没有任何共享状态可串扰；代价是顶层代码每次
 * 重跑，这正是落雪脚本的预期模型（它们本就按次请求设计）。
 * 会话严格单次使用：initialize / dispatchMusicUrl 各至多一次，
 * close 幂等且可并发调用。
 *
 * 线程模型：所有 evaluate 在本会话的专用单线程上串行；HTTP/定时器完成时
 * 在会话作用域里排队投递回调。pendingWork 的增减只走 Job 的
 * invokeOnCompletion——协程在启动前被取消时 finally 不执行，靠 finally
 * 记账会漏减、让探活误判「还有待办」干等到超时。
 *
 * 死循环：钉死的 quickjs-kt 1.0.0-alpha13 没有中断处理器（新版有，但与
 * 项目 Kotlin 2.0 不兼容，见 libs.versions.toml），native evaluate 一旦
 * 进入死循环，协程取消也停不下它。所以 evaluate 隔离在专用守护线程上，
 * 调用方超时即放弃等待、把该线程降到最低优先级并标记会话中毒（不再
 * close 引擎——close 会等 native 锁，同样挂死）；中毒线程会空转到进程
 * 结束，这是降级引擎的已知代价，全局中毒数有上限防 CPU 被逐个吃光。
 * 中毒只计数一次（CAS）：排队中的回调 evaluate 与 close 都会跟着超时，
 * 以前每个都给全局计数 +1，一个死循环脚本就能把上限吃满、让所有
 * 自定义源永久停摆。排队的 evaluate 在真正执行前复查中毒/关闭状态，
 * 绝不在已放弃的引擎上再跑脚本代码（那时全局 JavaVM 缓存可能已
 * 属于下一个引擎）。evaluate 的超时从真正开始执行起算，排队时间
 * 不算——否则一个慢回调会把后面排队的正常回调连环误杀成中毒。
 * 会话正常结束直接 close 整个上下文，不试图「修复」一个跑坏的脚本。
 *
 * 引擎生命周期全局串行（[engineGate]）：alpha13 的 native 层只有一个
 * 全局 JavaVM 缓存，initGlobals 时写入、releaseGlobals（close）时
 * 无条件清掉（jni_globals.c 的 clear_java_vm_cache）。两个引擎只要
 * 生命周期重叠，先 close 的那个就会把后者的宿主回调（__host_request
 * 等 binding_bridge 走 get_jni_env）打成 "vm is not cached"，请求
 * 永远投递不进去。所以同一时刻进程内只允许一个存活引擎：initialize
 * 拿门才建引擎，close 同步等 native 真关完才放门。自定义源解析本就
 * 低频，串行无感；这也顺带消除了旧 close 异步排队时「上个会话的
 * 关闭落到下个会话头上」的竞态（CI 单测即因此挂）。门的释放同样
 * CAS 只放一次：重复 close / 失败后重进 initialize 都不能把下一个
 * 会话的门误放或把门泄漏成全局死锁。
 */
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
    /**
     * 脚本最后一次请求的地址：它交回相对代理路径时按这个基准解析
     * （与网关通道同一口径）。基准本身过过请求准入策略，解析出的
     * 绝对地址再过形态校验+元数据封禁，安全边界不放松。
     */
    @Volatile var lastRequestUrl: String? = null
        private set
    @Volatile private var updateAlert: ScriptUpdateAlert? = null
    // 后台请求/定时器回调里未捕获的错误：只记录供超时文案点名，
    // 绝不直接判 musicUrl 失败——handler 的 Promise 才是权威结果，
    // 一个与本次解析无关的后台回调抛错不该把正常解析打死
    @Volatile private var lastCallbackError: String? = null
    private val resultDeferred = CompletableDeferred<JsonObject>()
    private var requestCount = 0
    private var pendingWork = 0
    private val timerJobs = mutableMapOf<Long, Job>()
    private val requestJobs = mutableMapOf<Long, Job>()

    /** 中毒标记只生效一次：同一引擎的连环超时只占一个全局名额 */
    private fun markPoisoned() {
        if (poisoned.compareAndSet(false, true)) {
            poisonedEngines.incrementAndGet()
            evalThread?.priority = Thread.MIN_PRIORITY
        }
    }

    private fun createEngine(): QuickJs {
        if (poisonedEngines.get() >= MAX_POISONED_ENGINES) {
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

    /**
     * 跑 shim + 脚本顶层，等 inited 声明；语法/运行时错误原样抛给调用方展示。
     * [requireDeclared] 导入探活为 true（必须拿到能力声明才算合格）；
     * 解析时为 false——声明导入时已存下，脚本顶层探活（比如请求本地
     * 网关）一时失败不该把整条脚本通道判死，handler 注册了就派发，
     * 成败由 handler 自己的结果说了算。
     */
    suspend fun initialize(requireDeclared: Boolean = true): SandboxInitOutcome {
        if (!initStarted.compareAndSet(false, true)) {
            throw CustomSourceException("脚本沙箱会话只能初始化一次")
        }
        engineGate.lock()
        gateHeld.set(true)
        // INIT_TIMEOUT 是探活总预算（顶层 + 等 inited），不是等 inited
        // 一段的预算；以前两段各算各的，最坏能占门 35 秒堵住所有解析。
        // 排队等门的时长不算脚本的账，拿到门才开始计时。
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.INIT_TIMEOUT_MS
        try {
            if (closed.get()) {
                // close 先于 initialize 完成：门是刚拿的、没人会替我们放，
                // 这里必须自己放，否则全局引擎门泄漏成死锁
                releaseGate()
                throw CustomSourceException("脚本沙箱已关闭")
            }
            engine = createEngine()
            evaluate(LxShim.script(scriptInfoJson()), "lx-shim.js")
            evaluate(script, "custom-source.js")
            awaitInited(deadlineMs)
            if (closed.get()) throw CustomSourceException("脚本沙箱已关闭")
            val declared = LxProtocol.parseDeclaredSources(initedData)
            if (declared.none { it.supportsMusicUrl } &&
                (requireDeclared || !handlerRegistered)
            ) {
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
        if (gateHeld.compareAndSet(true, false)) {
            engineGate.unlock()
        }
    }

    /**
     * 探活失败文案：点名断在哪一步。脚本顶层跑完了却没声明，常见原因
     * 各不相同（没注册 handler / 注册了但没 send inited / inited 形态
     * 不对 / 声明了平台但没 musicUrl 动作 / 脚本自己 console 报错后
     * 放弃），笼统报「没有声明」用户无从下手；日志尾巴一并带上。
     */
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

    /**
     * 派发一次动作（musicUrl/lyric/pic）并等脚本交回字符串结果：
     * lyric 的对象形态（{lyric,tlyric}）由 shim 序列化成 JSON 字符串，
     * 宿主再拆。会话仍只派发一次，限额与超时同 musicUrl。
     */
    suspend fun dispatchAction(envelopeJson: String, action: String): String {
        if (!initialized) {
            throw CustomSourceException("脚本沙箱尚未初始化完成，不能派发 $action")
        }
        if (!dispatchStarted.compareAndSet(false, true)) {
            throw CustomSourceException("脚本沙箱会话只能派发一次动作")
        }
        // RESOLVE_TIMEOUT 是派发总预算（含派发 evaluate 本身的排队/执行）
        val deadlineMs = System.currentTimeMillis() + SandboxLimits.RESOLVE_TIMEOUT_MS
        evaluate("__lx_dispatch(${jsonStringLiteral(envelopeJson)})", "dispatch.js")
        val result = awaitResult(deadlineMs)
        val ok = (result["ok"] as? JsonPrimitive)?.contentOrNull == "true"
        if (!ok) {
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
        if (remainingMs <= 0) throw resolveTimeout()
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
        if (!closed.compareAndSet(false, true)) return
        sessionScope.cancel()
        // 并发 close 时让正在等结果的 dispatch 立刻失败，
        // 而不是干等到解析总超时
        if (dispatchStarted.get() && !resultDeferred.isCompleted) {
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

    /**
     * 同步等 native 真关完才返回（调用方随后才放门）：alpha13 的 close
     * 会清全局 JavaVM 缓存，异步关闭一旦落到下一个引擎创建之后，
     * 下一个引擎的宿主回调就全断。关闭排队在 evaluate 线程上与
     * evaluate 串行；evaluate 自带超时并在超时时标中毒，所以这里
     * 等到的一定是已结束的 evaluate。超时兜底防极端挂死，按中毒
     * 放弃计数；close 抛错 = native 状态未知，同样按中毒放弃，
     * 不能当作正常关闭让下一个引擎踩雷。
     */
    private fun closeEngineAndWait(current: QuickJs) {
        val closing = evalExecutor.submit {
            if (!poisoned.get()) {
                runCatching { current.close() }.onFailure { markPoisoned() }
            }
        }
        awaitClosing(closing)
    }

    /**
     * 等待期间被中断也不能提前返回（调用方随即放门）：close 任务
     * 可能正在 native 里跑，放门后下一个引擎建好、这边迟到的
     * releaseGlobals 就会清掉它的 JavaVM 缓存。忍到超时为止，
     * 之后恢复中断标记。
     */
    private fun awaitClosing(closing: java.util.concurrent.Future<*>) {
        var interrupted = false
        val waitDeadline = System.currentTimeMillis() + CLOSE_TIMEOUT_MS
        while (true) {
            val remaining = waitDeadline - System.currentTimeMillis()
            if (remaining <= 0) {
                markPoisoned()
                break
            }
            try {
                closing.get(remaining, TimeUnit.MILLISECONDS)
                break
            } catch (e: TimeoutException) {
                markPoisoned()
                break
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    // ---------------------------------------------------------------- 宿主绑定

    /** 宿主桥入参提取：脚本传什么形态都不能让桥本身抛错，缺失/异形一律缺省 */
    private fun Array<*>.longArg(index: Int, default: Long = -1L): Long =
        (getOrNull(index) as? Number)?.toLong() ?: default

    private fun Array<*>.stringArg(index: Int): String? = getOrNull(index) as? String

    /**
     * 全部宿主绑定（只有这 8 条 function，无 define/property/asyncFunction，
     * 故无 Promise resolve 值跨桥；回调投递走 evaluate 字符串）。
     *
     * 返回类型纪律（release 真机血泪）：alpha13 的 native 转换层
     * （jobject_to_js_value.c）对 Boolean/String 等平台类走 IsInstanceOf，
     * 唯独 Unit 靠类名字符串 strcmp("kotlin.Unit") 识别。R8 把
     * kotlin.Unit 改名（如 I4.y）后识别失败，脚本第一次调 lx.send /
     * console.log 就抛 "Cannot convert java type 'I4.y' to a js value"，
     * debug/单测不混淆所以全绿。所以无返回值一律回 null（native 直接
     * 映射 JS null，shim 本就忽略这些返回值），绝不回 Unit；有返回值的
     * 只有 String/Boolean 两个 java.lang 平台类，改名改不到它们头上。
     * 入参同理：args 元素只按 String/Number 平台类提取。
     * 每条绑定显式写返回类型，preflight 守卫盯着这份白名单防回归；
     * kotlin.Unit 的 keep 规则另在 proguard/consumer rules 里做纵深防御。
     */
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
        if (!resultDeferred.isCompleted) resultDeferred.complete(payload)
    }

    private fun onScriptSend(payloadJson: String?) {
        if (payloadJson == null) return
        if (payloadJson.length > MAX_SEND_CHARS) {
            sendShapeError = "send 数据过大，已拒绝"
            return
        }
        val payload = parseObject(payloadJson) ?: return
        val event = (payload["event"] as? JsonPrimitive)?.contentOrNull ?: return
        val data = payload["data"] as? JsonObject
        // 事件分发表：未知事件静默忽略（脚本伪造也只影响诊断文案）；
        // data 形态校验在各事件处理器里，handlerRegistered 不看 data。
        when (event) {
            "__handlerRegistered" -> handlerRegistered = true
            "inited" -> onScriptInited(data)
            // updateAlert 只许一次：首份为准，后发不覆盖（shim 侧
            // 同口径先拦，这里是宿主权威门，脚本绕不过）。
            // updateUrl 过格式/长度校验，不合格只丢链接保留 log。
            "updateAlert" -> data?.let {
                if (updateAlert == null) {
                    updateAlert = ScriptUpdateAlert(
                        log = (it["log"] as? JsonPrimitive)?.contentOrNull
                            .orEmpty().take(2_000),
                        updateUrl = LxProtocol.sanitizeUpdateUrl(
                            (it["updateUrl"] as? JsonPrimitive)?.contentOrNull,
                        ),
                    )
                }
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
                val status = (data["status"] as? JsonPrimitive)?.contentOrNull
                if (status == "false") {
                    initStatusMessage =
                        (data["msg"] as? JsonPrimitive)?.contentOrNull?.take(300)
                            ?: "脚本未给出原因"
                }
            }
            else -> {
                // 后发的 inited 是脚本对声明的修正，以最新一份为准；
                // 以前首份获胜，先发空声明再补发的脚本会被误杀
                initedData = data
                sendShapeError = null
                val status = (data["status"] as? JsonPrimitive)?.contentOrNull
                initStatusMessage = if (status == "false") {
                    (data["msg"] as? JsonPrimitive)?.contentOrNull?.take(300)
                        ?: "脚本未给出原因"
                } else {
                    null
                }
            }
        }
    }

    /**
     * pendingWork 记账的唯一入口：启动前 +1，Job 完成（包括启动前被
     * 取消）时经 invokeOnCompletion -1 并摘掉登记。finally 记账在
     * 启动前取消时不执行，是探活干等/误判的根源，不能用。
     */
    private fun trackJob(
        registry: MutableMap<Long, Job>,
        id: Long,
        job: Job,
    ) {
        synchronized(registry) { registry[id] = job }
        job.invokeOnCompletion {
            synchronized(registry) {
                if (registry[id] === job) registry.remove(id)
            }
            synchronized(this) { pendingWork-- }
        }
    }

    private fun onScriptRequest(id: Long, payloadJson: String?) {
        if (closed.get() || poisoned.get()) return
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

    /**
     * 执行请求并等回调真正投递进脚本（回调里可能 send inited 或再发
     * 下一个请求）才返回，pendingWork 随 Job 结束才减：以前 deliver
     * 只是 launch 就立刻减，awaitInited 看到 pending=0 且宽限已过就
     * 判定「未声明 inited」，把靠请求拿配置再声明的正常脚本误杀——
     * 请求越慢（>800ms 宽限）越必挂。
     */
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
        if (closed.get() || poisoned.get()) return false
        synchronized(timerJobs) {
            if (timerJobs.size >= SandboxLimits.MAX_TIMERS && id !in timerJobs) return false
        }
        // interval 重装是同一个 id：旧 Job 就是当前正在投递回调的那个，
        // 取消它会把正在跑的 evaluate 协程打断、且它的收尾还会把新
        // Job 从登记表里摘掉——clearInterval 从此再也停不掉这个
        // interval。正确做法：不取消旧 Job（它投递完自然结束），
        // 登记表以新 Job 为准，摘除时按身份比对（trackJob）。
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
        if (initedData == null && sendShapeError == null) {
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
        if (poisoned.get()) {
            throw CustomSourceException("脚本执行超时被沙箱中断（可能陷入死循环）")
        }
        if (closed.get()) {
            throw CustomSourceException("脚本沙箱已关闭，回调不再投递")
        }
        val current = engine
            ?: throw CustomSourceException("脚本沙箱尚未初始化")
        val started = CompletableDeferred<Unit>()
        val done = sessionScope.async(evalDispatcher) {
            // 排队期间会话可能已中毒/关闭：绝不在已放弃的引擎上再跑
            // 脚本代码（全局 JavaVM 缓存可能已属于下一个引擎）
            if (poisoned.get() || closed.get()) {
                throw CustomSourceException("脚本沙箱已关闭，回调不再投递")
            }
            started.complete(Unit)
            // 必须用 Any? 接返回值：脚本顶层尾表达式可以是任何东西
            // （lx.send 返回 Promise、定时器回调返回字符串……），
            // evaluate<Unit> 会在 alpha13 的转换层抛
            // "No such type converter to convert ... to kotlin.Unit"，
            // 把正常脚本误杀成初始化失败。结果本就不看，丢弃即可。
            current.evaluate<Any?>(code, filename = filename)
            // 显式返回 Unit：evaluate 的结果可以是 null（shim 顶层
            // 就返回 null），若让 async 直接透传 Any?，下面的
            // withTimeoutOrNull 会把「正常返回 null」误判成超时，
            // 每个会话初始化即中毒——40 个单测全灭就是这么来的。
            Unit
        }
        try {
            awaitEvalStart(started, done)
            if (done.isCompleted) {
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

    /**
     * 等 evaluate 真正开始执行：超时从执行起算，排队不算。排队期间
     * 中毒/关闭则直接放弃等待，不重复计中毒名额。
     */
    private suspend fun awaitEvalStart(
        started: CompletableDeferred<Unit>,
        done: Deferred<*>,
    ) {
        while (!started.isCompleted && !done.isCompleted) {
            if (poisoned.get() || closed.get()) {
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
        val line = SCRIPT_LOCATION.find(raw)?.groupValues?.get(1)
        val where = line?.let { "，第 $it 行" }.orEmpty()
        val message = raw.lineSequence().firstOrNull { it.isNotBlank() }?.take(300)
            ?: "脚本执行出错"
        return "脚本错误（${stageOf(filename)}$where）：$message"
    }

    /**
     * 等 inited：脚本可能先发请求/挂定时器拿配置再声明。没有待办工作
     * 时短暂宽限后就判定未声明，不让导入/解析干等满总预算。
     */
    private suspend fun awaitInited(deadlineMs: Long) {
        val graceDeadline = System.currentTimeMillis() + INIT_GRACE_MS
        while (initedData == null) {
            if (closed.get()) return
            val now = System.currentTimeMillis()
            if (now >= deadlineMs) return
            val pending = synchronized(this) { pendingWork }
            if (pending == 0 && now >= graceDeadline) return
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
        if (headerEntries.size > MAX_REQUEST_HEADERS) {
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
        val SCRIPT_LOCATION = Regex("""\.js:(\d+)""")

        val STAGE_NAMES = mapOf(
            "lx-shim.js" to "沙箱兼容层初始化",
            "custom-source.js" to "脚本顶层执行",
            "dispatch.js" to "musicUrl 派发",
            "deliver.js" to "请求回调",
            "timer.js" to "定时器回调",
        )
    }
}
