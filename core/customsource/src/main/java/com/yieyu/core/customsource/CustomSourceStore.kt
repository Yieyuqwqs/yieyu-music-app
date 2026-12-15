package com.yieyu.core.customsource

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 同时启用的自定义源脚本上限（导入不限；解析按列表优先级串行试）。 */
const val MAX_ENABLED_SOURCES = 5

/** 自定义源的落盘与生命周期：脚本正文一份一个文件（明文，用户可审查），索引存 index.json；
 * 解析通道排序由设置层统一管（domain 的 ResolveChannel）。 */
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

    /** 从文本导入（粘贴/文件内容都走这里）。[originUrl] 非空表示链接导入，
     * 之后可手动更新。探活失败抛 [CustomSourceException] 且不落盘。 */
    suspend fun importScript(
        rawText: String,
        fallbackName: String = "",
        originUrl: String = "",
        replaceId: String? = null,
    ): CustomSource {
        val script = ScriptHeader.normalizeImported(rawText)
        val meta = ScriptHeader.parseMeta(script, fallbackName)
        val outcome = probe(script, meta)
        return commitImport(script, meta, outcome, originUrl, replaceId)
    }

    /** 从链接导入：只拉脚本文件本身（限长、只认 http/https），拉完走同一探活 */
    suspend fun importFromUrl(url: String): CustomSource {
        val normalized = normalizeImportUrl(url)
        val text = downloadScript(normalized, "链接导入")
        val fallback = fallbackNameOf(normalized)
        return importScript(text, fallbackName = fallback, originUrl = normalized)
    }

    /** 手动更新链接导入的源：重拉 + 探活，通过才替换，失败保留旧版并记错误 */
    suspend fun updateFromOrigin(id: String): CustomSource {
        val existing = _sources.value.firstOrNull { it.id == id }
            ?: throw CustomSourceException("这个自定义源不存在了")
        existing.originUrl.takeIf { it.isBlank() }?.let {
            throw CustomSourceException("这个源不是链接导入的，没有可更新的地址")
        }
        return try {
            val text = downloadScript(existing.originUrl, "更新")
            importScript(
                text,
                fallbackName = existing.meta.name,
                originUrl = existing.originUrl,
                replaceId = existing.id,
            )
        } catch (e: CustomSourceException) {
            // 记错误是诊断信息，不能反过来把真正的更新失败原因盖掉
            runCatching { recordError(id, e.message) }
            throw e
        }
    }

    /** 链接导入与手动更新共用的下载：同一套状态码/编码/网页误报判定。 */
    private suspend fun downloadScript(url: String, action: String): String {
        val response = try {
            http.execute(
                SandboxRequest(
                    url = url,
                    method = "GET",
                    timeoutMs = 20_000L,
                    maxResponseBytes = SandboxLimits.MAX_IMPORTED_BYTES.toLong(),
                ),
            )
        } catch (e: CustomSourceException) {
            throw CustomSourceException("${action}失败（下载脚本）：${e.message}")
        }
        response.statusCode.takeIf { it !in 200..299 }?.let {
            throw CustomSourceException(
                "${action}失败（下载脚本）：HTTP ${response.statusCode}" +
                    " ${response.statusMessage}"
                        .takeIf { response.statusMessage.isNotBlank() }.orEmpty(),
            )
        }
        // 非 UTF-8 响应走 bodyBase64 通道（UTF-16/GBK 脚本文件），
        // 以前直接看 bodyText 会误报「链接里没有脚本内容」
        val text = response.bodyBase64?.let { encoded ->
            val bytes = runCatching {
                java.util.Base64.getMimeDecoder().decode(encoded)
            }.getOrElse {
                throw CustomSourceException("${action}失败：下载到的内容解不开")
            }
            try {
                ScriptHeader.decodeImportedBytes(bytes)
            } catch (e: CustomSourceException) {
                throw CustomSourceException("${action}失败：${e.message}")
            }
        } ?: response.bodyText
        text.takeIf { it.isBlank() }?.let {
            throw CustomSourceException("${action}失败：链接里没有脚本内容")
        }
        text.trimStart { it.isWhitespace() || it == '\uFEFF' }
            .takeIf { it.startsWith("<") }?.let {
            throw CustomSourceException(
                "${action}失败：链接返回的是网页不是脚本文件" +
                    "（GitHub 等站点要用 raw 原始文件链接）",
            )
        }
        return text
    }

    /** 导入链接归一：用户常粘不带协议的地址（example.com/x.js），
     * 补 https 而不是让沙箱策略回一句「已拒绝未知协议」；带了别的协议或混有空格则点名说清。 */
    private fun normalizeImportUrl(url: String): String {
        val trimmed = url.trim()
        trimmed.takeIf { it.isEmpty() }?.let {
            throw CustomSourceException("链接导入失败：链接是空的")
        }
        trimmed.takeIf { it.any { ch -> ch.isWhitespace() } }?.let {
            throw CustomSourceException("链接导入失败：链接里混有空格，请检查是否复制完整")
        }
        return when {
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            "://" in trimmed -> throw CustomSourceException(
                "链接导入失败：只支持 http/https 链接",
            )
            else -> "https://$trimmed"
        }
    }

    /** 链接尾巴作兜底名：去 query/fragment 与 .js 后缀，百分号编码解回原文 */
    private fun fallbackNameOf(url: String): String {
        val segment = url.substringBefore('#').substringBefore('?')
            .substringAfterLast('/')
        return percentDecode(segment).removeSuffix(".js").ifBlank { "链接音源" }
    }

    private fun percentDecode(text: String): String {
        text.takeIf { '%' !in it }?.let { return it }
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val hex = text[i].takeIf { it == '%' && i + 2 < text.length }
                ?.let { text.substring(i + 1, i + 3).toIntOrNull(16) }
            hex?.let {
                bytes.write(it)
                i += 3
            } ?: run {
                bytes.write(text[i].toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** 探活：沙箱里跑顶层拿声明，不派发 musicUrl */
    suspend fun probe(script: String, meta: ScriptMeta): SandboxInitOutcome =
        withContext(Dispatchers.Default) {
            // 同 CustomSourceResolver：close() 同步等 native 关完，
            // 不能落在调用方线程（设置页探活多在 Main）冻住界面。
            val sandbox = QuickJsSandbox(script, meta, http)
            try {
                sandbox.initialize()
            } finally {
                sandbox.close()
            }
        }

    /** 探活通过后的落盘提交（锁内、不可取消、失败全回滚）。 */
    private suspend fun commitImport(
        script: String,
        meta: ScriptMeta,
        outcome: SandboxInitOutcome,
        originUrl: String,
        replaceId: String?,
    ): CustomSource = mutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            val current = _sources.value
            val hash = sha256Hex(script)
            val target = when {
                replaceId != null -> current.firstOrNull { it.id == replaceId }
                    ?: throw CustomSourceException(
                        "更新失败：这个自定义源已被删除，新版脚本未保存",
                    )
                else -> current.firstOrNull { existingHash(it) == hash }
                    ?: originUrl.takeIf { it.isNotBlank() }
                        ?.let { url -> current.firstOrNull { it.originUrl == url } }
            }
            val source = CustomSource(
                id = target?.id ?: UUID.randomUUID().toString(),
                meta = meta,
                // 手动更新保留启用状态；新导入默认启用，但同时启用上限
                // 5 个已满时先落盘为禁用（导入不限，启用排队由用户开关）
                enabled = target?.enabled?.takeIf { replaceId != null }
                    ?: (current.count { it.enabled && it.id != target?.id } <
                        MAX_ENABLED_SOURCES),
                originUrl = originUrl.ifBlank { target?.originUrl.orEmpty() },
                declaredSources = sanitizeDeclared(outcome.declaredSources),
                // updateAlert 只落盘展示，绝不自动下载执行它指向的代码
                updateAlert = sanitizeAlert(outcome.updateAlert),
                lastError = null,
                importedAtMs = target?.importedAtMs?.takeIf { it > 0 }
                    ?: System.currentTimeMillis(),
                scriptHash = hash,
            )
            val rest = current.filter { it.id != source.id }
            // 原地替换位置不变（更新不该悄悄改解析优先级）；新导入（含重复
            // 导入刷新）排最前——插入下标一式覆盖：替换取原位、新导入取 0
            val insertIndex = current.indexOfFirst { it.id == source.id }
                .takeIf { replaceId != null } ?: 0
            val newList = rest.toMutableList().apply {
                add(insertIndex.coerceAtMost(size), source)
            }
            writeScriptAndIndex(source, script, newList)
            source
        }
    }

    /** 已存源的指纹：索引里没有（旧版本导入的）就按脚本文件现算，文件丢了返回空 */
    private fun existingHash(source: CustomSource): String =
        source.scriptHash.ifBlank {
            scriptFile(source.id)
                .takeIf {
                    it.isFile && it.length() <= SandboxLimits.MAX_SCRIPT_BYTES
                }
                ?.let { file ->
                    runCatching {
                        sha256Hex(ScriptHeader.decodeImportedBytes(file.readBytes()))
                    }.getOrDefault("")
                }.orEmpty()
        }

    /** 脚本文件 + 索引的原子提交：临时文件写满再 rename 替换，任一步失败回滚内存列表与旧脚本文件。 */
    private fun writeScriptAndIndex(
        source: CustomSource,
        script: String,
        newList: List<CustomSource>,
    ) {
        val previousList = _sources.value
        val targetFile = scriptFile(source.id)
        val tmpFile = File(directory, targetFile.name + ".tmp")
        val previousBytes = targetFile
            .takeIf {
                it.isFile && it.length() <= SandboxLimits.MAX_IMPORTED_BYTES
            }
            ?.let { runCatching { it.readBytes() }.getOrNull() }
        try {
            directory.mkdirs()
            writeTextSynced(tmpFile, script)
            replaceFile(tmpFile, targetFile)
            _sources.value = newList
            persistLocked()
        } catch (e: Exception) {
            _sources.value = previousList
            runCatching {
                previousBytes?.let { targetFile.writeBytes(it) }
                    ?: targetFile.delete()
                tmpFile.delete()
            }
            throw CustomSourceException(
                "探活已通过，但保存脚本失败：${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    // ---------------------------------------------------------------- 生命周期

    suspend fun setEnabled(id: String, enabled: Boolean) = mutate { current ->
        // 最多同时启用 5 个：超限如实报错，不静默关掉别人的脚本
        val enabling = enabled &&
            current.firstOrNull { it.id == id }?.enabled != true
        val full = current.count { it.enabled } >= MAX_ENABLED_SOURCES
        when {
            enabling && full -> throw CustomSourceException(
                "最多同时启用 $MAX_ENABLED_SOURCES 个脚本，" +
                    "先关掉一个再启用这个（导入数量不限）",
            )
            else -> Unit
        }
        current.mapById(id) {
            it.copy(
                enabled = enabled,
                lastError = it.lastError.takeUnless { enabled },
            )
        }
    }

    suspend fun delete(id: String) {
        var deleted = false
        mutate { current ->
            deleted = current.any { it.id == id }
            current.filter { it.id != id }
        }
        // 索引先落盘再删文件：反过来索引写失败回滚后，源还在、
        // 脚本却没了。文件删不掉只是留个孤儿，不影响一致性。
        deleted.takeIf { it }?.let {
            withContext(Dispatchers.IO) { runCatching { scriptFile(id).delete() } }
        }
    }

    /** 脚本间优先级：列表顺序即尝试顺序，上移一位 */
    suspend fun moveUp(id: String) = mutate { current ->
        current.toMutableList().apply {
            indexOfFirst { it.id == id }.takeIf { it > 0 }
                ?.let { index -> add(index - 1, removeAt(index)) }
        }
    }

    /** 脚本间优先级下移一位（与上移同一落盘路径） */
    suspend fun moveDown(id: String) = mutate { current ->
        current.toMutableList().apply {
            indexOfFirst { it.id == id }.takeIf { it in 0 until lastIndex }
                ?.let { index -> add(index + 1, removeAt(index)) }
        }
    }

    /** 记录最近失败（解析层调用），成功时清掉。诊断信息尽力而为：落盘失败只保留内存值，
     * 绝不抛错盖掉调用方正在处理的真失败（解析成功后清错误失败，更不能把成功变成失败）。记录探活评分（只展示不改排序）；落盘失败保留内存值不抛 */
    suspend fun recordHealth(id: String, health: ScriptHealth) {
        val capped = health.copy(
            score = health.score.coerceIn(0, 100),
            grade = health.grade.take(16),
            // 落盘口脱敏：完整签名直链不进 detail（异常 message 常带 URL）
            detail = sanitizeHealthDetail(health.detail)
                .take(SandboxLimits.MAX_UPDATE_ALERT_CHARS),
            qualityLabel = health.qualityLabel.take(32),
        )
        mutate(bestEffort = true) { current ->
            current.mapById(id) { it.copy(health = capped) }
        }
    }

    suspend fun recordError(id: String, message: String?) {
        val capped = message?.take(SandboxLimits.MAX_UPDATE_ALERT_CHARS)
        mutate(bestEffort = true) { current ->
            current.mapById(id) { it.copy(lastError = capped) }
        }
    }

    /** 按 id 改一个源、其余原样：开关/健康/错误记录的统一形态 */
    private fun List<CustomSource>.mapById(
        id: String,
        transform: (CustomSource) -> CustomSource,
    ): List<CustomSource> = map { source ->
        source.takeIf { it.id != id } ?: transform(source)
    }

    /** 列表变更的统一提交：锁内改内存 + 落索引，落盘失败回滚内存并把原因抛给调用方；
     * 无实际变化（重复开关/已删/已在最前）不写盘。提交段不可取消，免得取消落在改内存与写索引之间。 */
    private suspend fun mutate(
        bestEffort: Boolean = false,
        transform: (List<CustomSource>) -> List<CustomSource>,
    ) = mutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            val previous = _sources.value
            val updated = transform(previous)
            updated.takeIf { it == previous }?.let { return@withContext }
            _sources.value = updated
            try {
                persistLocked()
            } catch (e: Exception) {
                bestEffort.takeUnless { it }?.let {
                    _sources.value = previous
                    throw CustomSourceException(
                        "保存失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    /** 读脚本正文；文件丢了返回 null（索引与文件不一致时如实暴露） */
    suspend fun readScript(id: String): String? = withContext(Dispatchers.IO) {
        val file = scriptFile(id).takeIf { it.isFile }
            ?: return@withContext null
        file.length().takeIf { it > SandboxLimits.MAX_SCRIPT_BYTES }?.let {
            throw CustomSourceException(
                "自定义源脚本文件异常过大（${file.length() / 1024}KB），" +
                    "请删除后重新导入",
            )
        }
        // 存的永远是 UTF-8 明文；用户在外部把文件改存成 GBK/UTF-16
        // 时也按导入同一套编码识别读回来，而不是喂引擎一串 �
        ScriptHeader.decodeImportedBytes(file.readBytes())
    }

    /** 内容指纹：给 UI 显示「这份脚本和上次导入的是不是同一份」 */
    fun fingerprint(script: String): String = sha256Hex(script).take(12)

    private fun sha256Hex(script: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(script.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ---------------------------------------------------------------- 落盘

    private fun scriptFile(id: String): File {
        // id 只由本类生成（UUID），仍做一层清洗防路径穿越
        val safe = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        return File(directory, "$safe.js")
    }

    private fun indexFile(): File = File(directory, "index.json")
    private fun backupIndexFile(): File = File(directory, "index.json.bak")

    private fun loadFromDisk() {
        // 构造期调用（Hilt 注入即触发）：索引损坏/读失败只降级，
        // 绝不能让设置页入口因为一份坏索引崩掉
        val loaded = readIndex(indexFile()) ?: readIndex(backupIndexFile())
            ?: run {
            // 索引与备份都读不开：把坏索引留一份副本再降级为空，
            // 免得下一次导入落盘直接把唯一的数据痕迹覆盖掉
            runCatching {
                val index = indexFile()
                val corrupt = File(directory, "index.json.corrupt")
                index.takeIf { it.isFile && !corrupt.exists() }
                    ?.let { it.copyTo(corrupt) }
            }
            _sources.value = emptyList()
            return
        }
        _sources.value = loaded
            // id 是脚本文件名的来源：空白/带路径字符的 id、重复 id
            // 都是索引被改坏的形态，留着只会互相覆盖脚本文件
            .filter { source ->
                source.id.isNotBlank() &&
                    source.id.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            }
            .distinctBy { it.id }
            .map { source ->
                scriptFile(source.id).takeIf { it.isFile }?.let { source }
                    ?: run {
                    // 脚本文件丢了如实留着这条（禁用 + 点名原因），用户还能更新恢复或删除；以前静默过滤，
                    // 源凭空消失且下次落盘把索引里的痕迹也抹掉
                    source.copy(
                        enabled = false,
                        lastError = source.lastError
                            ?: "脚本文件丢失，已禁用；链接导入的可点「更新」恢复，" +
                            "或删除后重新导入",
                    )
                }
            }
    }

    /** 读一份索引；文件不存在/不是 JSON 对象/结构不对都返回 null 交给备份兜底 */
    private fun readIndex(file: File): List<CustomSource>? = runCatching {
        file.takeUnless {
            it.isFile && it.length() <= SandboxLimits.MAX_IMPORTED_BYTES * 2
        }?.let { return null }
        val root = json.parseToJsonElement(file.readText(Charsets.UTF_8)) as? JsonObject
            ?: return null
        val array = root["sources"] as? JsonArray ?: return null
        array.mapNotNull { element -> (element as? JsonObject)?.let { parseSource(it) } }
    }.getOrNull()

    private fun persistLocked() {
        val payload = buildJsonObject {
            putJsonArray("sources") {
                _sources.value.forEach { source -> add(sourceToJson(source)) }
            }
        }.toString()
        directory.mkdirs()
        val tmp = File(directory, "index.json.tmp")
        writeTextSynced(tmp, payload)
        // 替换前把当前这份好索引轮换成 .bak：新索引写坏/写一半断电时，启动还能按上一份恢复，
        // 而不是全部源凭空消失。当前索引本身已坏时不轮换，免得把好备份冲掉。
        val index = indexFile()
        index.takeIf { it.isFile && readIndex(it) != null }?.let {
            runCatching { it.copyTo(backupIndexFile(), overwrite = true) }
        }
        replaceFile(tmp, index)
    }

    /** 临时文件替换目标：rename 在同目录内是原子的。个别文件系统不允许覆盖 rename 时退回删后
     * rename——中间断电也还有 .bak 兜底；绝不直写截断目标文件，那正是索引写坏一半的来源。 */
    private fun replaceFile(tmp: File, target: File) {
        tmp.renameTo(target).takeIf { it }?.let { return }
        target.delete()
        tmp.renameTo(target).takeUnless { it }?.let {
            tmp.delete()
            throw IOException("无法写入 ${target.name}")
        }
    }

    /** 写满并刷盘：rename 之前数据真落盘，断电不留空文件 */
    private fun writeTextSynced(file: File, text: String) {
        FileOutputStream(file).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
    }

    // 脚本自报数据的落盘上限：声明与 updateAlert 都来自不可信脚本，
    // 不截断的话一份脚本能把 index.json 撑到几 MB、卡片刷满屏
    private fun sanitizeDeclared(declared: List<DeclaredSource>): List<DeclaredSource> =
        declared.take(SandboxLimits.MAX_DECLARED_SOURCES).map { item ->
            item.copy(
                code = item.code.take(32),
                name = item.name.take(120),
                actions = item.actions.take(16).map { it.take(64) },
                qualitys = item.qualitys.take(16).map { it.take(64) },
            )
        }

    private fun sanitizeAlert(alert: ScriptUpdateAlert?): ScriptUpdateAlert? =
        alert?.copy(
            log = alert.log.take(SandboxLimits.MAX_UPDATE_ALERT_CHARS),
            updateUrl = alert.updateUrl.take(SandboxLimits.MAX_UPDATE_ALERT_CHARS),
        )

    private fun sourceToJson(source: CustomSource): JsonObject = buildJsonObject {
        put("id", source.id)
        put("enabled", source.enabled)
        put("originUrl", source.originUrl)
        put("importedAtMs", source.importedAtMs)
        put("scriptHash", source.scriptHash)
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
        source.health?.let { health ->
            putJsonObject("health") {
                put("score", health.score)
                put("grade", health.grade)
                put("detail", health.detail)
                put("checkedAtMs", health.checkedAtMs)
                put("qualityLabel", health.qualityLabel)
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
                name = (metaObj?.str("name") ?: "未命名音源").take(120),
                description = metaObj?.str("description").orEmpty().take(500),
                version = metaObj?.str("version").orEmpty().take(64),
                author = metaObj?.str("author").orEmpty().take(120),
                homepage = metaObj?.str("homepage").orEmpty().take(500),
            ),
            enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull
                ?: (obj.str("enabled") == "true"),
            originUrl = obj.str("originUrl").orEmpty().take(2048),
            declaredSources = sanitizeDeclared(declared),
            updateAlert = sanitizeAlert(
                alertObj?.let {
                    ScriptUpdateAlert(
                        log = it.str("log").orEmpty(),
                        updateUrl = it.str("updateUrl").orEmpty(),
                    )
                },
            ),
            lastError = obj.str("lastError")?.take(SandboxLimits.MAX_UPDATE_ALERT_CHARS),
            importedAtMs = (obj["importedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
            scriptHash = obj.str("scriptHash").orEmpty().take(64),
            health = (obj["health"] as? JsonObject)?.let { healthObj ->
                ScriptHealth(
                    score = ((healthObj["score"] as? JsonPrimitive)?.contentOrNull
                        ?.toIntOrNull() ?: 0).coerceIn(0, 100),
                    grade = healthObj.str("grade").orEmpty().take(16),
                    detail = healthObj.str("detail").orEmpty()
                        .take(SandboxLimits.MAX_UPDATE_ALERT_CHARS),
                    checkedAtMs = (healthObj["checkedAtMs"] as? JsonPrimitive)
                        ?.longOrNull ?: 0L,
                    qualityLabel = healthObj.str("qualityLabel").orEmpty().take(32),
                )
            },
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
}
