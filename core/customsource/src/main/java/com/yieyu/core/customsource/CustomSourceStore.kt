package com.yieyu.core.customsource

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 自定义源的落盘与生命周期：脚本正文一份一个文件（明文，用户可审查），
 * 索引存 index.json；解析通道排序由设置层统一管（domain 的 ResolveChannel）。全部在 App 私有目录，不进备份的
 * 账号数据、也不与平台 cookie 混放。
 *
 * 导入即探活：先在沙箱里跑一遍顶层拿到 inited 声明，跑不通就不落盘，
 * 错误原样返回给 UI——不存一份「装上了但用不了」的假状态。
 */
class CustomSourceStore(
    private val directory: File,
    private val http: SandboxHttpExecutor,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val _sources = MutableStateFlow<List<CustomSource>>(emptyList())
    val sources: StateFlow<List<CustomSource>> = _sources.asStateFlow()

    init {
        loadFromDisk()
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 从文本导入（粘贴/文件内容都走这里）。[originUrl] 非空表示链接导入，
     * 之后可手动更新。探活失败抛 [CustomSourceException] 且不落盘。
     */
    suspend fun importScript(
        rawText: String,
        fallbackName: String = "",
        originUrl: String = "",
        replaceId: String? = null,
    ): CustomSource {
        val script = ScriptHeader.normalizeImported(rawText)
        val meta = ScriptHeader.parseMeta(script, fallbackName)
        val outcome = probe(script, meta)
        val source = CustomSource(
            id = replaceId ?: UUID.randomUUID().toString(),
            meta = meta,
            enabled = true,
            originUrl = originUrl,
            declaredSources = outcome.declaredSources,
            updateAlert = outcome.updateAlert,
            lastError = null,
            importedAtMs = System.currentTimeMillis(),
        )
        mutex.withLock {
            try {
                withContext(Dispatchers.IO) {
                    directory.mkdirs()
                    scriptFile(source.id).writeText(script, Charsets.UTF_8)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw CustomSourceException(
                    "探活已通过，但保存脚本失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
            val current = _sources.value.filter { it.id != source.id }
            // 新导入的排最前：用户刚装的源通常就想先用它
            _sources.value = listOf(source) + current
            persistLocked()
        }
        return source
    }

    /** 从链接导入：只拉脚本文件本身（限长、只认 http/https），拉完走同一探活 */
    suspend fun importFromUrl(url: String): CustomSource {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) throw CustomSourceException("链接导入失败：链接是空的")
        val response = try {
            http.execute(
                SandboxRequest(url = trimmed, method = "GET", timeoutMs = 20_000L),
            )
        } catch (e: CustomSourceException) {
            throw CustomSourceException("链接导入失败（下载脚本）：${e.message}")
        }
        if (response.statusCode !in 200..299) {
            throw CustomSourceException(
                "链接导入失败（下载脚本）：HTTP ${response.statusCode}" +
                    if (response.statusMessage.isBlank()) "" else " ${response.statusMessage}",
            )
        }
        // 非 UTF-8 响应走 bodyBase64 通道（UTF-16/GBK 脚本文件），
        // 以前直接看 bodyText 会误报「链接里没有脚本内容」
        val text = if (response.bodyBase64 != null) {
            val bytes = runCatching {
                java.util.Base64.getMimeDecoder().decode(response.bodyBase64)
            }.getOrElse {
                throw CustomSourceException("链接导入失败：下载到的内容解不开")
            }
            ScriptHeader.decodeImportedBytes(bytes)
        } else {
            response.bodyText
        }
        if (text.isBlank()) throw CustomSourceException("链接导入失败：链接里没有脚本内容")
        if (text.trimStart().startsWith("<")) {
            throw CustomSourceException(
                "链接导入失败：链接返回的是网页不是脚本文件" +
                    "（GitHub 等站点要用 raw 原始文件链接）",
            )
        }
        val fallback = trimmed.substringAfterLast('/').substringBefore('?')
            .removeSuffix(".js").ifBlank { "链接音源" }
        return importScript(text, fallbackName = fallback, originUrl = trimmed)
    }

    /** 手动更新链接导入的源：重拉 + 探活，通过才替换，失败保留旧版并记错误 */
    suspend fun updateFromOrigin(id: String): CustomSource {
        val existing = _sources.value.firstOrNull { it.id == id }
            ?: throw CustomSourceException("这个自定义源不存在了")
        if (existing.originUrl.isBlank()) {
            throw CustomSourceException("这个源不是链接导入的，没有可更新的地址")
        }
        return try {
            val response = http.execute(
                SandboxRequest(url = existing.originUrl, method = "GET", timeoutMs = 20_000L),
            )
            if (response.statusCode !in 200..299) {
                throw CustomSourceException("更新失败：HTTP ${response.statusCode}")
            }
            importScript(
                response.bodyText,
                fallbackName = existing.meta.name,
                originUrl = existing.originUrl,
                replaceId = existing.id,
            ).also { updated ->
                if (!existing.enabled) setEnabled(updated.id, false)
            }
        } catch (e: CustomSourceException) {
            recordError(id, e.message)
            throw e
        }
    }

    /** 探活：沙箱里跑顶层拿声明，不派发 musicUrl */
    suspend fun probe(script: String, meta: ScriptMeta): SandboxInitOutcome {
        val sandbox = QuickJsSandbox(script, meta, http)
        try {
            return sandbox.initialize()
        } finally {
            sandbox.close()
        }
    }

    // ---------------------------------------------------------------- 生命周期

    suspend fun setEnabled(id: String, enabled: Boolean) = mutex.withLock {
        _sources.value = _sources.value.map {
            if (it.id == id) it.copy(enabled = enabled, lastError = if (enabled) null else it.lastError)
            else it
        }
        persistLocked()
    }

    suspend fun delete(id: String) = mutex.withLock {
        _sources.value = _sources.value.filter { it.id != id }
        withContext(Dispatchers.IO) { scriptFile(id).delete() }
        persistLocked()
    }

    /** 脚本间优先级：列表顺序即尝试顺序，上移一位 */
    suspend fun moveUp(id: String) = mutex.withLock {
        val list = _sources.value.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index > 0) {
            val item = list.removeAt(index)
            list.add(index - 1, item)
            _sources.value = list
            persistLocked()
        }
    }

    /** 记录最近失败（解析层调用），成功时清掉 */
    suspend fun recordError(id: String, message: String?) = mutex.withLock {
        _sources.value = _sources.value.map {
            if (it.id == id) it.copy(lastError = message) else it
        }
        persistLocked()
    }

    /** 读脚本正文；文件丢了返回 null（索引与文件不一致时如实暴露） */
    suspend fun readScript(id: String): String? = withContext(Dispatchers.IO) {
        val file = scriptFile(id)
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    }

    /** 内容指纹：给 UI 显示「这份脚本和上次导入的是不是同一份」 */
    fun fingerprint(script: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(script.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(12)

    // ---------------------------------------------------------------- 落盘

    private fun scriptFile(id: String): File {
        // id 只由本类生成（UUID），仍做一层清洗防路径穿越
        val safe = id.filter { it.isLetterOrDigit() || it == '-' }
        return File(directory, "$safe.js")
    }

    private fun indexFile(): File = File(directory, "index.json")

    private fun loadFromDisk() {
        // 构造期调用（Hilt 注入即触发）：索引损坏/读失败只降级为空列表，
        // 绝不能让设置页入口因为一份坏索引崩掉
        runCatching {
            val file = indexFile()
            if (!file.isFile) return
            val root = json.parseToJsonElement(file.readText(Charsets.UTF_8)) as JsonObject
            _sources.value = (root["sources"] as? JsonArray)
                ?.mapNotNull { element -> (element as? JsonObject)?.let { parseSource(it) } }
                ?.filter { scriptFile(it.id).isFile }
                ?: emptyList()
        }
    }

    private suspend fun persistLocked() {
        val payload = buildJsonObject {
            putJsonArray("sources") {
                _sources.value.forEach { source -> add(sourceToJson(source)) }
            }
        }.toString()
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            val tmp = File(directory, "index.json.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            // rename 失败必须暴露：以前忽略返回值，界面报导入成功、
            // 重启后源却消失，是最难查的那种假成功
            if (!tmp.renameTo(indexFile())) {
                // 目标已存在时部分文件系统不允许覆盖 rename，退回直写
                indexFile().writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun sourceToJson(source: CustomSource): JsonObject = buildJsonObject {
        put("id", source.id)
        put("enabled", source.enabled)
        put("originUrl", source.originUrl)
        put("importedAtMs", source.importedAtMs)
        source.lastError?.let { put("lastError", it) }
        putJsonObject("meta") {
            put("name", source.meta.name)
            put("description", source.meta.description)
            put("version", source.meta.version)
            put("author", source.meta.author)
            put("homepage", source.meta.homepage)
        }
        putJsonArray("declaredSources") {
            source.declaredSources.forEach { declared ->
                add(buildJsonObject {
                    put("code", declared.code)
                    put("name", declared.name)
                    putJsonArray("actions") { declared.actions.forEach { add(JsonPrimitive(it)) } }
                    putJsonArray("qualitys") { declared.qualitys.forEach { add(JsonPrimitive(it)) } }
                })
            }
        }
        source.updateAlert?.let { alert ->
            putJsonObject("updateAlert") {
                put("log", alert.log)
                put("updateUrl", alert.updateUrl)
            }
        }
    }

    private fun parseSource(obj: JsonObject): CustomSource? {
        val id = obj.str("id") ?: return null
        val metaObj = obj["meta"] as? JsonObject
        val declared = (obj["declaredSources"] as? JsonArray)?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            DeclaredSource(
                code = item.str("code") ?: return@mapNotNull null,
                name = item.str("name").orEmpty(),
                actions = item.stringList("actions"),
                qualitys = item.stringList("qualitys"),
            )
        } ?: emptyList()
        val alertObj = obj["updateAlert"] as? JsonObject
        return CustomSource(
            id = id,
            meta = ScriptMeta(
                name = metaObj?.str("name") ?: "未命名音源",
                description = metaObj?.str("description").orEmpty(),
                version = metaObj?.str("version").orEmpty(),
                author = metaObj?.str("author").orEmpty(),
                homepage = metaObj?.str("homepage").orEmpty(),
            ),
            enabled = obj.str("enabled") == "true",
            originUrl = obj.str("originUrl").orEmpty(),
            declaredSources = declared,
            updateAlert = alertObj?.let {
                ScriptUpdateAlert(
                    log = it.str("log").orEmpty(),
                    updateUrl = it.str("updateUrl").orEmpty(),
                )
            },
            lastError = obj.str("lastError"),
            importedAtMs = (obj["importedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
}
