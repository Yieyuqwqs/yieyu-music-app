package com.yieyu.music

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 版本更新检查结果：三种结局分开呈现，不把失败装成「已是最新」 */
sealed interface UpdateCheckResult {
    data class NewVersion(
        val tag: String,
        val name: String,
        val notes: String,
        val pageUrl: String,
    ) : UpdateCheckResult

    data class UpToDate(val latestTag: String) : UpdateCheckResult

    data class Failed(val reason: String) : UpdateCheckResult
}

/**
 * 查 GitHub Releases 最新版（Yieyuqwqs/yieyu-music-app）。
 * 只提示 + 跳转发布页，绝不自动下载/安装不明 APK——装不装、装哪个
 * 由用户在发布页自己决定。仓库还没有 release 时 GitHub 回 404，
 * 如实报「还没有发布版本」，不编造。
 */
object UpdateChecker {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/Yieyuqwqs/yieyu-music-app/releases/latest"
    const val RELEASES_PAGE =
        "https://github.com/Yieyuqwqs/yieyu-music-app/releases"

    /** 发布 JSON（含更新说明）上限：限长读，不整份吞进内存 */
    private const val MAX_RESPONSE_BYTES = 1024 * 1024

    suspend fun check(currentVersionName: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(LATEST_RELEASE_API).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "YieYuMusic-UpdateCheck")
                }
                val conn = checkNotNull(connection)
                val code = conn.responseCode
                if (code == 404) {
                    return@withContext UpdateCheckResult.Failed(
                        "GitHub 上还没有发布版本（releases 为空）",
                    )
                }
                if (code !in 200..299) {
                    return@withContext UpdateCheckResult.Failed(
                        "检查失败：GitHub 回 HTTP $code",
                    )
                }
                val body = conn.inputStream.use {
                    it.readBytesCapped(
                        MAX_RESPONSE_BYTES,
                        "发布信息过大（超过 ${MAX_RESPONSE_BYTES / 1024}KB）",
                    ).decodeToString()
                }
                val json = JSONObject(body)
                val tag = json.optString("tag_name").trim()
                if (tag.isEmpty()) {
                    return@withContext UpdateCheckResult.Failed(
                        "检查失败：发布信息里没有版本号",
                    )
                }
                if (isNewer(tag, currentVersionName)) {
                    UpdateCheckResult.NewVersion(
                        tag = tag,
                        name = json.optString("name").ifBlank { tag },
                        notes = json.optString("body").trim(),
                        pageUrl = json.optString("html_url").ifBlank { RELEASES_PAGE },
                    )
                } else {
                    UpdateCheckResult.UpToDate(tag)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateCheckResult.Failed(
                    "检查失败：${e.message ?: e.javaClass.simpleName}（网络不通时稍后再试）",
                )
            } finally {
                // 错误码/异常路径不读 body，不主动断开会把连接
                // 挂在 keep-alive 池里等超时
                connection?.disconnect()
            }
        }

    /** 语义版本比较：剥 v 前缀与 -后缀，按段比数字；解析不了就不算新版 */
    internal fun isNewer(tag: String, currentVersionName: String): Boolean {
        val latest = parseVersion(tag) ?: return false
        val current = parseVersion(currentVersionName) ?: return false
        for (i in 0 until maxOf(latest.size, current.size)) {
            val a = latest.getOrElse(i) { 0 }
            val b = current.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parseVersion(raw: String): List<Int>? {
        val core = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
        if (core.isEmpty()) return null
        val parts = core.split('.').map { it.toIntOrNull() ?: return null }
        return parts.takeIf { it.isNotEmpty() }
    }
}
