package com.yieyu.music

import android.os.Build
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
        /** 按本机 ABI 选中的 APK 直链（选不到为 null，退回发布页） */
        val downloadUrl: String?,
        /** 选中的 APK 文件名（带架构，用户下载前能核对） */
        val assetName: String?,
    ) : UpdateCheckResult

    data class UpToDate(val latestTag: String) : UpdateCheckResult

    data class Failed(val reason: String) : UpdateCheckResult
}

/**
 * 查 GitHub Releases 最新版（Yieyuqwqs/yieyu-music-app）。
 * 只提示 + 给出按本机 ABI 选好的 APK 直链（选不到退回发布页），
 * 绝不自动下载/安装——装不装由用户自己决定。ABI 分包后发布页有
 * 四个包，让用户自己认架构容易装错，所以选包在代码里按
 * [Build.SUPPORTED_ABIS] 顺序做，选不到只回退 universal，
 * 绝不拿错架构包凑数。仓库还没有 release 时 GitHub 回 404，
 * 如实报「还没有发布版本」，不编造。
 */
/** GitHub release 附件（只取 APK 选包需要的名字与直链） */
internal data class ApkAsset(val name: String, val downloadUrl: String)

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
                    val asset = selectApkAsset(
                        assets = parseApkAssets(json),
                        supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    )
                    UpdateCheckResult.NewVersion(
                        tag = tag,
                        name = json.optString("name").ifBlank { tag },
                        notes = json.optString("body").trim(),
                        pageUrl = json.optString("html_url").ifBlank { RELEASES_PAGE },
                        downloadUrl = asset?.downloadUrl,
                        assetName = asset?.name,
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

    /** 分包架构全集：名字里带这些词的包只许给对应架构的设备 */
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    /**
     * 按设备 ABI 选包：[supportedAbis] 是系统给的优先顺序（64 位在前），
     * 逐个找名字带该架构的 APK；一个都对不上（未知架构/发布页没传
     * 分包）回退 universal 包；连 universal 都没有时，认分包前那种
     * 不带架构词的旧 universal 包名。错架构包永远不选——装错架构
     * 轻则装不上，重则 native 库缺失闪退。选不出返回 null，
     * 上层退回发布页让用户自己看。
     */
    internal fun selectApkAsset(
        assets: List<ApkAsset>,
        supportedAbis: List<String>,
    ): ApkAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val byDeviceAbi = supportedAbis.firstNotNullOfOrNull { abi ->
            apks.firstOrNull { it.name.contains(abi, ignoreCase = true) }
        }
        val universal = apks.firstOrNull {
            it.name.contains("universal", ignoreCase = true)
        }
        val legacyUniversal = apks.firstOrNull { asset ->
            KNOWN_ABIS.none { asset.name.contains(it, ignoreCase = true) }
        }
        return byDeviceAbi ?: universal ?: legacyUniversal
    }

    private fun parseApkAssets(json: JSONObject): List<ApkAsset> {
        val array = json.optJSONArray("assets") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString("name").trim()
            val url = item.optString("browser_download_url").trim()
            ApkAsset(name, url).takeIf { name.isNotEmpty() && url.isNotEmpty() }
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
