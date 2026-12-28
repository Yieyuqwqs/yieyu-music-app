package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** 软件内下载更新的结局：成功给本机文件，失败如实报因，不跳浏览器兜底。 */
sealed interface UpdateDownloadResult {
    data class Ready(val file: File) : UpdateDownloadResult
    data class Failed(val reason: String) : UpdateDownloadResult
}

/** 软件内下载新包：白名单链接进、缓存目录落盘、进度回调、包名与签名校验后
 * 才交给系统安装器。链接在检查阶段已过白名单，这里下载前与重定向后各复检一遍。 */
object UpdateDownloader {

    /** 安装包体积上限：现包约 26MB，封顶防异常响应把缓存写爆 */
    private const val MAX_APK_BYTES = 200L * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    suspend fun download(
        context: Context,
        url: String,
        assetName: String?,
        sha256: String? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        runCatching {
            UpdateChecker.isTrustedUpdateUrl(url).takeIf { it }
                ?: error("下载链接不在可信名单里，已拒绝")
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val name = assetName?.takeIf { it.endsWith(".apk", true) }
                ?: "yieyu-update.apk"
            val target = File(dir, name)
            val part = File(dir, "$name.part")
            fetch(url, part, onProgress)
            verifySha256(part, sha256)
            verify(context, part)
            part.renameTo(target).takeIf { it }
                ?: error("下载完成但文件落盘失败")
            UpdateDownloadResult.Ready(target)
        }.getOrElse { e ->
            when (e) {
                is CancellationException -> throw e
                else -> UpdateDownloadResult.Failed(
                    "下载失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
    }

    private suspend fun fetch(
        url: String,
        part: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "YieYuMusic-UpdateDownload")
            }
            val conn = checkNotNull(connection)
            (conn.responseCode in 200..299).takeIf { it }
                ?: error("服务器回 HTTP ${conn.responseCode}")
            UpdateChecker.isTrustedUpdateUrl(conn.url.toString()).takeIf { it }
                ?: error("下载被重定向到不可信地址，已拒绝")
            val total = conn.contentLengthLong
            (total in 1..MAX_APK_BYTES || total <= 0).takeIf { it }
                ?: error("安装包体积异常，已拒绝")
            var downloaded = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    generateSequence { input.read(buffer) }
                        .takeWhile { it > 0 }
                        .forEach { count ->
                            coroutineContext.ensureActive()
                            downloaded += count
                            (downloaded <= MAX_APK_BYTES).takeIf { it }
                                ?: error("安装包体积异常，已拒绝")
                            output.write(buffer, 0, count)
                            onProgress(downloaded, total)
                        }
                }
            }
            (downloaded > 0).takeIf { it } ?: error("下载到空文件")
            (total <= 0 || downloaded == total).takeIf { it }
                ?: error("下载不完整（$downloaded/$total 字节）")
        } finally {
            connection?.disconnect()
        }
    }

    /** 清单带了 SHA256 就核对下载物，不符如实报、不弹安装；没带则跳过，
     * 后面还有包名与签名校验兜底。 */
    private fun verifySha256(file: File, expected: String?) {
        expected?.let { want ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                generateSequence { input.read(buffer) }
                    .takeWhile { it > 0 }
                    .forEach { digest.update(buffer, 0, it) }
            }
            val actual = digest.digest()
                .joinToString("") { "%02x".format(it) }
            (actual == want.lowercase()).takeIf { it }
                ?: error("SHA256 校验不符，下载物与清单对不上，已拒绝安装")
        }
    }

    /** 校验下载物真是自家包：包名一致且签名证书与本机已装版有交集，
     * 对不上直接拒装，不把来历不明的包递给系统安装器。 */
    private fun verify(context: Context, file: File) {
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(
            file.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES,
        ) ?: error("下载文件不是有效安装包")
        (archive.packageName == context.packageName).takeIf { it }
            ?: error("安装包包名对不上（${archive.packageName}），已拒绝")
        val installed = pm.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val archiveSigners = signerDigests(archive.signingInfo)
        val installedSigners = signerDigests(installed.signingInfo)
        archiveSigners.intersect(installedSigners).isNotEmpty().takeIf { it }
            ?: error("安装包签名与本机版本对不上，已拒绝")
    }

    private fun signerDigests(
        info: android.content.pm.SigningInfo?,
    ): Set<String> =
        info?.apkContentsSigners.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()

    /** 弹系统安装器；没给「安装未知应用」权限先去系统设置页授权，回来再点安装。 */
    fun install(context: Context, file: File): String? =
        runCatching {
            canInstall(context).takeIf { it } ?: run {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return@runCatching "还没给安装权限，已打开系统设置，允许后回来点安装"
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            null
        }.getOrElse { e -> "打不开系统安装器：${e.message ?: e.javaClass.simpleName}" }

    private fun canInstall(context: Context): Boolean =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                context.packageManager.canRequestPackageInstalls()
            else -> true
        }
}
