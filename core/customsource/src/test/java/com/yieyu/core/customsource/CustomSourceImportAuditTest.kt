package com.yieyu.core.customsource

import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 导入/管理链审计回归：重复导入、更新保状态、并发竞态、落盘失败
 * 回滚、索引损坏恢复、编码与大小上限。脚本全部自写最小样例。
 */
class CustomSourceImportAuditTest {

    private class FakeHttp(
        var handler: suspend (SandboxRequest) -> SandboxResponse,
    ) : SandboxHttpExecutor {
        val requests = mutableListOf<SandboxRequest>()
        override suspend fun execute(request: SandboxRequest): SandboxResponse {
            synchronized(requests) { requests += request }
            return handler(request)
        }
    }

    private fun ok(body: String) = SandboxResponse(200, "OK", emptyMap(), body)

    private fun script(name: String, version: String = "1.0", extra: String = ""): String = """
        /**
         * @name $name
         * @version $version
         * @author audit-test
         */
        lx.on('request', () => Promise.resolve('https://cdn.example.com/a.mp3'))
        $extra
        lx.send('inited', { sources: { wy: {
          name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
    """.trimIndent()

    private fun tempDir(): File = Files.createTempDirectory("custom-source-audit").toFile()

    private suspend fun expectFailure(needle: String, block: suspend () -> Unit) {
        try {
            block()
            fail("应失败：$needle")
        } catch (e: CustomSourceException) {
            assertTrue("文案应包含「$needle」，实际：${e.message}", e.message!!.contains(needle))
        }
    }

    @Test
    fun duplicateImport_refreshesInPlaceInsteadOfStacking() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("重复源")) }
            val store = CustomSourceStore(dir, http)
            val first = store.importScript(script("重复源"))
            store.setEnabled(first.id, false)

            // 同一份脚本再粘贴导入：原地刷新并启用，不叠第二份
            val again = store.importScript(script("重复源"))
            assertEquals(first.id, again.id)
            assertEquals(1, store.sources.value.size)
            assertTrue(again.enabled)

            // 同一内容改走链接导入：仍是同一份，并记下链接供之后更新
            val viaLink = store.importFromUrl("https://example.com/dup.js")
            assertEquals(first.id, viaLink.id)
            assertEquals(1, store.sources.value.size)
            assertEquals("https://example.com/dup.js", viaLink.originUrl)

            // 同一链接内容变了再导入：原地换成新版，仍只有一份
            http.handler = { ok(script("重复源", version = "2.0")) }
            val updated = store.importFromUrl("https://example.com/dup.js")
            assertEquals(first.id, updated.id)
            assertEquals(1, store.sources.value.size)
            assertEquals("2.0", updated.meta.version)
            assertTrue(store.readScript(first.id)!!.contains("@version 2.0"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyIndexWithoutHash_stillDedupsByScriptFile() = runBlocking {
        val dir = tempDir()
        try {
            val body = script("旧索引源")
            File(dir, "legacy-id.js").writeText(body)
            File(dir, "index.json").writeText(
                """
                {"sources":[{"id":"legacy-id","enabled":true,"originUrl":"",
                 "importedAtMs":1,"meta":{"name":"旧索引源","description":"",
                 "version":"1.0","author":"","homepage":""},
                 "declaredSources":[{"code":"wy","name":"wy",
                 "actions":["musicUrl"],"qualitys":["128k"]}]}]}
                """.trimIndent(),
            )
            val store = CustomSourceStore(dir, FakeHttp { ok(body) })
            assertEquals(1, store.sources.value.size)
            val reimported = store.importScript(body)
            assertEquals("legacy-id", reimported.id)
            assertEquals(1, store.sources.value.size)
            assertTrue(reimported.scriptHash.isNotBlank())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun update_preservesEnabledAndPosition_andDecodesNonUtf8() = runBlocking {
        val dir = tempDir()
        try {
            val gbk = Charset.forName("GBK")
            fun gbkResponse(body: String) = SandboxResponse(
                statusCode = 200,
                statusMessage = "OK",
                headers = emptyMap(),
                bodyText = "",
                bodyBase64 = Base64.getEncoder().encodeToString(body.toByteArray(gbk)),
            )
            val http = FakeHttp { gbkResponse(script("链接源", version = "1.0")) }
            val store = CustomSourceStore(dir, http)
            // GBK 脚本链接导入（bodyBase64 通道）
            val linked = store.importFromUrl("https://example.com/linked.js")
            assertEquals("链接源", linked.meta.name)
            val other = store.importScript(script("另一个源"))
            assertEquals(listOf(other.id, linked.id), store.sources.value.map { it.id })
            store.setEnabled(linked.id, false)

            // GBK 新版更新：以前更新只看 bodyText 会误报内容为空；
            // 且更新不许把禁用的源启用、也不许把它顶到最前
            http.handler = { gbkResponse(script("链接源", version = "2.0")) }
            val updated = store.updateFromOrigin(linked.id)
            assertEquals("2.0", updated.meta.version)
            assertFalse(updated.enabled)
            assertEquals(listOf(other.id, linked.id), store.sources.value.map { it.id })
            assertTrue(store.readScript(linked.id)!!.contains("@version 2.0"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun update_failureKeepsOldScriptAndRecordsError() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("稳定源", version = "1.0")) }
            val store = CustomSourceStore(dir, http)
            val source = store.importFromUrl("https://example.com/stable.js")

            http.handler = { ok("<html><body>not a script</body></html>") }
            expectFailure("网页不是脚本") { store.updateFromOrigin(source.id) }
            assertTrue(store.readScript(source.id)!!.contains("@version 1.0"))
            assertTrue(store.sources.value.single().lastError!!.contains("网页"))

            http.handler = { SandboxResponse(404, "Not Found", emptyMap(), "") }
            expectFailure("HTTP 404") { store.updateFromOrigin(source.id) }
            assertTrue(store.readScript(source.id)!!.contains("@version 1.0"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun update_racingDeleteOrDisable_usesStateAtCommitTime() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("竞态源", version = "1.0")) }
            val store = CustomSourceStore(dir, http)
            val source = store.importFromUrl("https://example.com/race.js")

            // 下载期间用户禁用：更新完成不能把刚禁用的源重新启用
            http.handler = {
                store.setEnabled(source.id, false)
                ok(script("竞态源", version = "2.0"))
            }
            val updated = store.updateFromOrigin(source.id)
            assertFalse(updated.enabled)
            assertEquals("2.0", updated.meta.version)

            // 下载期间用户删除：更新不能把已删的源复活
            http.handler = {
                store.delete(source.id)
                ok(script("竞态源", version = "3.0"))
            }
            expectFailure("已被删除") { store.updateFromOrigin(source.id) }
            assertTrue(store.sources.value.isEmpty())
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".js") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun probeFailure_leavesDiskAndListUntouched() = runBlocking {
        val dir = tempDir()
        try {
            val store = CustomSourceStore(dir, FakeHttp { ok("") })
            val good = store.importScript(script("好源"))
            val indexBefore = File(dir, "index.json").readText()
            expectFailure("") { store.importScript("const = broken (") }
            assertEquals(listOf(good.id), store.sources.value.map { it.id })
            assertEquals(indexBefore, File(dir, "index.json").readText())
            assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".js") })
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 把 index.json 换成非空目录，模拟索引写不进去（磁盘/权限故障） */
    private fun blockIndex(dir: File) {
        val index = File(dir, "index.json")
        index.delete()
        index.mkdirs()
        File(index, "occupant").writeText("x")
    }

    private fun unblockIndex(dir: File) {
        File(dir, "index.json").deleteRecursively()
    }

    @Test
    fun persistFailure_rollsBackImportAndUpdate() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("回滚源", version = "1.0")) }
            val store = CustomSourceStore(dir, http)
            val source = store.importFromUrl("https://example.com/rollback.js")

            blockIndex(dir)
            // 新导入落盘失败：列表不变、不留孤儿脚本文件
            expectFailure("保存脚本失败") { store.importScript(script("新源")) }
            assertEquals(listOf(source.id), store.sources.value.map { it.id })
            assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".js") })

            // 更新落盘失败：旧脚本原样保留，错误如实记录
            http.handler = { ok(script("回滚源", version = "2.0")) }
            expectFailure("保存脚本失败") { store.updateFromOrigin(source.id) }
            assertTrue(store.readScript(source.id)!!.contains("@version 1.0"))
            assertEquals("1.0", store.sources.value.single().meta.version)
            assertTrue(store.sources.value.single().lastError!!.contains("保存"))

            // 开关落盘失败：内存状态回滚，不出现「报失败但已切换」
            expectFailure("保存失败") { store.setEnabled(source.id, false) }
            assertTrue(store.sources.value.single().enabled)

            unblockIndex(dir)
            store.setEnabled(source.id, false)
            val reloaded = CustomSourceStore(dir, http)
            assertEquals(1, reloaded.sources.value.size)
            assertFalse(reloaded.sources.value.single().enabled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptIndex_recoversFromBackup_thenDegradesSafely() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok("") }
            val store = CustomSourceStore(dir, http)
            val source = store.importScript(script("恢复源"))
            // 第二次落盘把上一份好索引轮换成 .bak
            store.setEnabled(source.id, false)

            File(dir, "index.json").writeText("not json {{{")
            val recovered = CustomSourceStore(dir, http)
            assertEquals(listOf(source.id), recovered.sources.value.map { it.id })

            // 备份也坏：降级为空但留坏索引副本，且之后还能正常导入
            File(dir, "index.json.bak").writeText("also broken")
            val degraded = CustomSourceStore(dir, http)
            assertTrue(degraded.sources.value.isEmpty())
            assertTrue(File(dir, "index.json.corrupt").isFile)
            degraded.importScript(script("恢复源"))
            assertEquals(1, degraded.sources.value.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingScriptFile_keptDisabledAndRecoverableByUpdate() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("丢失源")) }
            val store = CustomSourceStore(dir, http)
            val source = store.importFromUrl("https://example.com/missing.js")
            File(dir, "${source.id}.js").delete()

            val reloaded = CustomSourceStore(dir, http)
            val kept = reloaded.sources.value.single()
            assertFalse(kept.enabled)
            assertTrue(kept.lastError!!.contains("脚本文件丢失"))

            val restored = reloaded.updateFromOrigin(source.id)
            assertTrue(File(dir, "${source.id}.js").isFile)
            assertFalse(restored.enabled)
            reloaded.setEnabled(source.id, true)
            assertTrue(CustomSourceStore(dir, http).sources.value.single().enabled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lifecycle_moveEnableDeletePersistAcrossReload() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok("") }
            val store = CustomSourceStore(dir, http)
            val a = store.importScript(script("甲源"))
            val b = store.importScript(script("乙源"))
            assertEquals(listOf(b.id, a.id), store.sources.value.map { it.id })
            store.moveUp(a.id)
            store.setEnabled(b.id, false)

            val reloaded = CustomSourceStore(dir, http)
            assertEquals(listOf(a.id, b.id), reloaded.sources.value.map { it.id })
            assertFalse(reloaded.sources.value.first { it.id == b.id }.enabled)

            reloaded.delete(b.id)
            val afterDelete = CustomSourceStore(dir, http)
            assertEquals(listOf(a.id), afterDelete.sources.value.map { it.id })
            assertFalse(File(dir, "${b.id}.js").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentImportsAndLifecycle_stayConsistent() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok("") }
            val store = CustomSourceStore(dir, http)
            // 并发导入同一份脚本：探活并行、提交串行去重，只留一份
            val imported = listOf(
                async { store.importScript(script("并发源")) },
                async { store.importScript(script("并发源")) },
            ).awaitAll()
            assertEquals(imported[0].id, imported[1].id)
            assertEquals(1, store.sources.value.size)

            val others = listOf("并发乙", "并发丙").map { store.importScript(script(it)) }
            val ids = store.sources.value.map { it.id }
            // 开关/排序/记错误并发打：最终内存与落盘必须一致
            ids.flatMap { id ->
                listOf(
                    async { store.setEnabled(id, false) },
                    async { store.moveUp(id) },
                    async { store.recordError(id, "并发错误") },
                    async { store.setEnabled(id, true) },
                )
            }.awaitAll()
            assertEquals(3, store.sources.value.size)
            assertEquals(store.sources.value, CustomSourceStore(dir, http).sources.value)
            assertTrue(others.all { other -> ids.contains(other.id) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importFromUrl_normalizesAndNamesFailures() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok(script("裸链接源")) }
            val store = CustomSourceStore(dir, http)
            // 不带协议的地址补 https，而不是报「未知协议」
            val source = store.importFromUrl("example.com/path/bare.js")
            assertEquals("https://example.com/path/bare.js", http.requests.last().url)
            assertEquals("https://example.com/path/bare.js", source.originUrl)

            val callsBefore = http.requests.size
            expectFailure("只支持 http/https") { store.importFromUrl("ftp://example.com/x.js") }
            expectFailure("混有空格") { store.importFromUrl("https://example.com/a b.js") }
            expectFailure("链接是空的") { store.importFromUrl("  ") }
            assertEquals(callsBefore, http.requests.size)

            http.handler = { ok("<!DOCTYPE html><html></html>") }
            expectFailure("网页不是脚本") { store.importFromUrl("https://example.com/page") }
            http.handler = { ok("   ") }
            expectFailure("没有脚本内容") { store.importFromUrl("https://example.com/empty.js") }
            http.handler = { SandboxResponse(500, "Server Error", emptyMap(), "") }
            expectFailure("HTTP 500") { store.importFromUrl("https://example.com/err.js") }
            assertEquals(1, store.sources.value.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun updateAlert_storedForDisplayNeverFetched_andCapped() = runBlocking {
        val dir = tempDir()
        try {
            val http = FakeHttp { ok("") }
            val store = CustomSourceStore(dir, http)
            val body = script(
                "提示源",
                extra = "lx.send('updateAlert', { log: 'x'.repeat(5000), " +
                    "updateUrl: 'https://example.com/new.js' })",
            )
            val source = store.importScript(body)
            // updateAlert 只展示：导入过程绝不去拉它指向的地址
            assertTrue(http.requests.isEmpty())
            assertEquals("https://example.com/new.js", source.updateAlert!!.updateUrl)
            assertEquals(SandboxLimits.MAX_UPDATE_ALERT_CHARS, source.updateAlert.log.length)
            val reloaded = CustomSourceStore(dir, http).sources.value.single()
            assertEquals(source.updateAlert, reloaded.updateAlert)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun declaredSources_cappedAtImport() = runBlocking {
        val dir = tempDir()
        try {
            val store = CustomSourceStore(dir, FakeHttp { ok("") })
            val body = """
                lx.on('request', () => Promise.resolve('https://cdn.example.com/a.mp3'))
                const sources = { wy: { name: 'wy', type: 'music',
                  actions: ['musicUrl'], qualitys: ['128k'] } }
                for (let i = 0; i < 40; i++) {
                  sources['s' + i] = { name: 's', type: 'music',
                    actions: ['musicUrl'], qualitys: ['128k'] }
                }
                lx.send('inited', { sources })
            """.trimIndent()
            val source = store.importScript(body)
            assertEquals(SandboxLimits.MAX_DECLARED_SOURCES, source.declaredSources.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}

class ScriptHeaderAuditTest {

    @Test
    fun decode_utf16WithoutBom_andUtf32Named() {
        val body = "/** @name 无BOM源 */\nconsole.log('中文')"
        val decoded = ScriptHeader.decodeImportedBytes(body.toByteArray(Charsets.UTF_16LE))
        assertTrue(decoded.contains("无BOM源"))
        assertFalse(decoded.contains('\u0000'))

        val utf32 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) +
            body.toByteArray(Charset.forName("UTF-32LE"))
        try {
            ScriptHeader.decodeImportedBytes(utf32)
            fail("UTF-32 应点名拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("UTF-32"))
        }

        // 截断的 UTF-16（奇数字节）点名编码，不产出带 � 的脚本
        val truncated = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x61)
        try {
            ScriptHeader.decodeImportedBytes(truncated)
            fail("截断 UTF-16 应被拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("编码"))
        }
    }

    @Test
    fun normalize_rejectsNulAndOversizeRaw() {
        try {
            ScriptHeader.normalizeImported("console.log(1)\u0000console.log(2)")
            fail("空字节应被拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("空字节"))
        }
        try {
            ScriptHeader.normalizeImported("x".repeat(SandboxLimits.MAX_IMPORTED_CHARS + 1))
            fail("超大原文应被拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("太大"))
        }
    }

    @Test
    fun normalize_gzPayloadDecodesGbk() {
        val plain = "/** @name 压缩中文源 */\nconsole.log('中文')"
        val compressed = java.io.ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use {
                it.write(plain.toByteArray(Charset.forName("GBK")))
            }
        }.toByteArray()
        val encoded = "gz_" + Base64.getEncoder().encodeToString(compressed)
        assertTrue(ScriptHeader.normalizeImported(encoded).contains("压缩中文源"))
    }

    @Test
    fun parseMeta_licenseMentionDoesNotHijackHeader_andCapsFields() {
        val body = """
            /* 格式说明：@name 是名称字段，@version 是版本字段 */
            /**
             * @name 真正的源
             * @version 2.0
             * @author someone
             */
            console.log(1)
        """.trimIndent()
        val meta = ScriptHeader.parseMeta(body, "兜底名")
        assertEquals("真正的源", meta.name)
        assertEquals("2.0", meta.version)

        val longName = "名".repeat(200)
        val capped = ScriptHeader.parseMeta(
            "/**\n * @name $longName\n * @name 第二个名字\n */\nconsole.log(1)",
            "兜底名",
        )
        assertEquals(120, capped.name.length)
    }
}
