package com.yieyu.music

import com.yieyu.feature.settings.BuildConfig

import android.os.Build
import com.yieyu.core.domain.util.SensitiveStrings
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.yieyu.core.domain.util.readBytesCapped

/** 版本更新检查结果：结局分开呈现，不把失败/比不出装成「已是最新」 */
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
        /** 远端 CI 编号（解析不出为 null）；新旧按它比，不看恒定的 versionName */
        val remoteRun: Int? = null,
        /** 本机包的 CI 编号，本地包为 0 */
        val currentRun: Int = 0,
        /** 远端短 commit，核对用 */
        val commit: String? = null,
        /** true = 查到 CI 包但比不出新旧（本地包/远端无编号），给直链自己核对 */
        val comparisonUnknown: Boolean = false,
        /** 清单/发布资产带的 SHA256 校验值（小写十六进制），下载完核对；缺了为 null */
        val sha256: String? = null,
    ) : UpdateCheckResult

    data class UpToDate(
        val latestTag: String,
        val remoteRun: Int? = null,
        val currentRun: Int = 0,
        val commit: String? = null,
    ) : UpdateCheckResult

    data class Failed(val reason: String) : UpdateCheckResult
}

/** 查新包双路：优先自有云服务中继（北京同机 18082 更新清单，国内直连稳），
 * 中继无数据/失败再回退 GitHub 滚动 prerelease「ci-latest」（国内直连常超时）。
 * versionName 恒为 0.0.0.1 比不出新旧，按 CI 编号与本机包的
 * BuildConfig.CI_RUN_NUMBER 比。查到新版由用户点软件内下载（UpdateDownloader），
 * 校验后弹系统安装，不自动下载。 */
data class ApkAsset(
    val name: String,
    val downloadUrl: String,
    val sha256: String? = null,
)

/** 新旧判定：远端编号缺失或本机是本地包（编号 0）都算比不出，不冒充已是最新 */
enum class UpdateVerdict { NEWER, UP_TO_DATE, UNKNOWN }

object UpdateChecker {

    private const val CI_LATEST_API =
        "https://api.github.com/repos/Yieyuqwqs/yieyu-music-app/releases/tags/ci-latest"
    const val RELEASES_PAGE =
        "https://github.com/Yieyuqwqs/yieyu-music-app/releases"

    /** 发布 JSON（含更新说明）上限：限长读，不整份吞进内存 */
    private const val MAX_RESPONSE_BYTES = 1024 * 1024

    suspend fun check(currentVersionName: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            checkRelay() ?: checkGitHub()
        }

    /** 云服务中继地址：与一起听同口径，从预置解析地址换同机云服务端口 */
    internal fun cloudBaseUrl(gatewayBase: String): String =
        gatewayBase.removeSuffix(":18083").removeSuffix(":8080") + ":18082"

    /** 中继清单 versionCode 口径 run 编号×10+ABI 偏移，还原 run 编号；
     * 清单没填（0）或形态不对回 null，上层回退 GitHub，不猜。 */
    internal fun relayRemoteRun(versionCode: Int): Int? =
        (versionCode / 10).takeIf { versionCode >= 10 }

    /** 下载链接白名单：只许 https，github.com 还须限定自有仓库 releases 路径，
     * 别人仓库的包链接不认；两个重定向域是 GitHub 下载 302 的落点、路径不透明，
     * 只认域名。中继走明文 HTTP，清单可被中间人篡改，链接不合规整份清单作废、
     * 回退 GitHub 直连，绝不把任意地址递给用户点。 */
    private val TRUSTED_REDIRECT_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    private fun trustedHostPath(host: String?, path: String): Boolean =
        host in TRUSTED_REDIRECT_HOSTS ||
            (host == "github.com" &&
                path.lowercase().startsWith(
                    "/yieyuqwqs/yieyu-music-app/releases/",
                ))

    internal fun isTrustedUpdateUrl(url: String): Boolean =
        runCatching { java.net.URI(url.trim()) }.getOrNull()?.let { uri ->
            uri.scheme?.lowercase() == "https" &&
                uri.userInfo == null &&
                trustedHostPath(uri.host?.lowercase(), uri.path.orEmpty())
        } ?: false

    /** 中继有可用数据：编号与白名单直链都得有，缺一算没填/被篡改、回退直连 */
    internal fun relayHasData(versionCode: Int, url: String): Boolean =
        relayRemoteRun(versionCode) != null && isTrustedUpdateUrl(url)

    /** 先问自有中继：有清单数据就按它判新旧；无数据/网络失败回 null
     * 让上层回退 GitHub 直连，不把中继没填装成已是最新。
     * 清单全是公开信息，服务端只读放开，这里不带任何令牌（明文 HTTP 不发密钥）。 */
    private fun checkRelay(): UpdateCheckResult? {
        var connection: HttpURLConnection? = null
        return try {
            val url = cloudBaseUrl(SensitiveStrings.publicGatewayBase) +
                SensitiveStrings.cloudUpdatePath
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "YieYuMusic-UpdateCheck")
            }
            val conn = checkNotNull(connection)
            (conn.responseCode in 200..299).takeIf { it } ?: return null
            val body = conn.inputStream.use {
                it.readBytesCapped(
                    MAX_RESPONSE_BYTES,
                    "更新清单过大（超过 ${MAX_RESPONSE_BYTES / 1024}KB）",
                ).decodeToString()
            }
            val latest = JSONObject(body).optJSONObject("latest") ?: return null
            val versionCode = latest.optInt("versionCode")
            val downloadUrl = latest.optString("url").trim()
            relayHasData(versionCode, downloadUrl).takeIf { it } ?: return null
            val remoteRun = relayRemoteRun(versionCode)
            val currentRun = BuildConfig.CI_RUN_NUMBER
            when (verdict(remoteRun, currentRun)) {
                UpdateVerdict.UP_TO_DATE -> UpdateCheckResult.UpToDate(
                    latestTag = "ci-latest",
                    remoteRun = remoteRun,
                    currentRun = currentRun,
                )
                UpdateVerdict.NEWER, UpdateVerdict.UNKNOWN ->
                    UpdateCheckResult.NewVersion(
                        tag = "ci-latest",
                        name = latest.optString("versionName")
                            .ifBlank { "CI 包" },
                        notes = latest.optString("notes").trim(),
                        pageUrl = RELEASES_PAGE,
                        downloadUrl = downloadUrl,
                        assetName = downloadUrl.substringAfterLast('/')
                            .takeIf { it.endsWith(".apk", ignoreCase = true) },
                        remoteRun = remoteRun,
                        currentRun = currentRun,
                        comparisonUnknown =
                            verdict(remoteRun, currentRun) ==
                                UpdateVerdict.UNKNOWN,
                        sha256 = normalizeSha256(latest.optString("sha256")),
                    )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun checkGitHub(): UpdateCheckResult =
        run {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(CI_LATEST_API).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "YieYuMusic-UpdateCheck")
                }
                val conn = checkNotNull(connection)
                val code = conn.responseCode
                (code == 404).takeIf { it }?.let { _ ->
                    return@run UpdateCheckResult.Failed(
                        "GitHub 上还没有 CI 包（ci-latest 不存在），稍后再试",
                    )
                }
                (code == 403 || code == 429).takeIf { it }?.let { _ ->
                    return@run UpdateCheckResult.Failed(
                        "检查被 GitHub 限流了（HTTP $code），稍后再试；" +
                            "这不代表已是最新",
                    )
                }
                (code !in 200..299).takeIf { it }?.let { _ ->
                    return@run UpdateCheckResult.Failed(
                        "检查失败：GitHub 回 HTTP $code，稍后再试",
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
                tag.isEmpty().takeIf { it }?.let { _ ->
                    return@run UpdateCheckResult.Failed(
                        "检查失败：发布信息里没有版本号",
                    )
                }
                val notes = json.optString("body").trim()
                val remoteRun = parseCiRunNumber(notes)
                val currentRun = BuildConfig.CI_RUN_NUMBER
                val commit = parseCiCommit(
                    notes = notes,
                    targetCommitish = json.optString("target_commitish").trim(),
                )
                when (verdict(remoteRun, currentRun)) {
                    UpdateVerdict.UP_TO_DATE -> UpdateCheckResult.UpToDate(
                        latestTag = tag,
                        remoteRun = remoteRun,
                        currentRun = currentRun,
                        commit = commit,
                    )
                    UpdateVerdict.NEWER, UpdateVerdict.UNKNOWN -> {
                        val asset = selectApkAsset(
                            assets = parseApkAssets(json),
                            supportedAbis = Build.SUPPORTED_ABIS.toList(),
                        )
                        UpdateCheckResult.NewVersion(
                            tag = tag,
                            name = json.optString("name").ifBlank { tag },
                            notes = notes,
                            pageUrl = json.optString("html_url")
                                .takeIf { isTrustedUpdateUrl(it) }
                                ?: RELEASES_PAGE,
                            downloadUrl = asset?.downloadUrl,
                            assetName = asset?.name,
                            remoteRun = remoteRun,
                            currentRun = currentRun,
                            commit = commit,
                            comparisonUnknown =
                                verdict(remoteRun, currentRun) ==
                                    UpdateVerdict.UNKNOWN,
                            sha256 = asset?.sha256,
                        )
                    }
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

    /** 从 release notes 手动解析 CI 编号（格式「run #754」），不用正则；
     * 解析不出回 null，上层按比不出处理，不猜。 */
    internal fun parseCiRunNumber(notes: String): Int? {
        val marker = "run #"
        val start = notes.indexOf(marker).takeIf { it >= 0 }
            ?.plus(marker.length) ?: return null
        val digits = notes.substring(start).takeWhile { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it > 0 }
    }

    /** 远端 commit：优先 target_commitish（标签指向的提交），
     * 缺了再从 notes 的「commit <sha>」里手动取，取短 7 位核对用。 */
    internal fun parseCiCommit(notes: String, targetCommitish: String): String? {
        val fromTarget = targetCommitish.trim()
            .takeIf { it.length >= 7 && it.all { c -> c.isHexDigit() } }
        val marker = "commit "
        val fromNotes = notes.indexOf(marker).takeIf { it >= 0 }
            ?.let { notes.substring(it + marker.length) }
            ?.takeWhile { it.isHexDigit() }
            ?.takeIf { it.length >= 7 }
        return (fromTarget ?: fromNotes)?.take(7)
    }

    /** SHA256 校验值归一：剥 sha256: 前缀、转小写，形态不对（非 64 位十六进制）
     * 回 null 按没带校验值处理，不拿坏值误杀下载。 */
    internal fun normalizeSha256(raw: String): String? =
        raw.trim().lowercase().removePrefix("sha256:")
            .takeIf { it.length == 64 && it.all { c -> c.isHexDigit() } }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** 按 CI 编号判新旧：远端缺编号或本机本地包（0）都比不出 */
    internal fun verdict(remoteRun: Int?, currentRun: Int): UpdateVerdict =
        when {
            remoteRun == null || currentRun <= 0 -> UpdateVerdict.UNKNOWN
            remoteRun > currentRun -> UpdateVerdict.NEWER
            else -> UpdateVerdict.UP_TO_DATE
        }

    /** 分包架构全集：名字里带这些词的包只许给对应架构的设备 */
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    /** 按设备 ABI 选包：[supportedAbis] 是系统给的优先顺序（64 位在前），逐个找名字带该架构的 APK；
     * 一个都对不上（未知架构/发布页没传分包）回退 universal 包。 */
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
            ApkAsset(name, url, normalizeSha256(item.optString("digest")))
                .takeIf {
                    name.isNotEmpty() && isTrustedUpdateUrl(url)
                }
        }
    }

    /** 语义版本比较：剥 v 前缀与 -后缀，按段比数字；解析不了就不算新版。
     * 现行口径按 CI 编号比（见 verdict），此函数留给正式版 tag 出现时复用。 */
    internal fun isNewer(tag: String, currentVersionName: String): Boolean {
        val latest = parseVersion(tag) ?: return false
        val current = parseVersion(currentVersionName) ?: return false
        // 逐段比：第一个不同的段决定新旧，全同则不算新版
        return (0 until maxOf(latest.size, current.size)).asSequence()
            .map { latest.getOrElse(it) { 0 } to current.getOrElse(it) { 0 } }
            .firstOrNull { (a, b) -> a != b }
            ?.let { (a, b) -> a > b } ?: false
    }

    private fun parseVersion(raw: String): List<Int>? {
        val core = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
        core.isEmpty().takeIf { it }?.let { _ -> return null }
        val parts = core.split('.').map { it.toIntOrNull() ?: return null }
        return parts.takeIf { it.isNotEmpty() }
    }
}
