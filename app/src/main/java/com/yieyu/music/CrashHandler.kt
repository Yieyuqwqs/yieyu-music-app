package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.util.Log
import com.yieyu.core.domain.util.LogRedactor
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局崩溃捕获：保存堆栈到文件 + 拉起全屏崩溃页显示堆栈。
 * 文件位置（可直接用文件管理器拿到）：
 *   /sdcard/Android/data/com.yieyu.musicplayer/files/crash/  （每个崩溃一个 txt）
 *   /data/data/com.yieyu.musicplayer/files/crash/last.txt
 *
 * 崩溃页跑在独立进程（Manifest 里 `android:process=":crash"`）：
 * 主进程随后被默认 handler 杀掉也不会把崩溃页一起带走。
 */
object CrashHandler {

    private const val TAG = "yieyu-crash"

    /** Intent extra 上限：堆栈再长也只传这么多，完整版在文件里；超 Binder 上限会静默失败 */
    private const val MAX_TRACE_EXTRA_CHARS = 100_000

    /** 每个目录保留的崩溃文件数，老的删掉，不无限堆积 */
    private const val MAX_CRASH_FILES = 10

    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        // 重复 install 会让 handler 链到自己身上自递归，只装一次
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // 落盘/展示/分享前先脱敏：异常 message 可能把 cookie、直链签名
            // 原样带出来，日志文件不该成为凭据的第二份副本
            val trace = LogRedactor.redact(buildString {
                appendLine("tid=${thread.name}")
                appendLine("time=${System.currentTimeMillis()}")
                appendLine(Log.getStackTraceString(throwable))
            })

            Log.e(TAG, trace)
            runCatching { persist(appContext, trace) }
            runCatching {
                appContext.startActivity(
                    Intent(appContext, CrashActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        .putExtra(
                            CrashActivity.EXTRA_TRACE,
                            if (trace.length > MAX_TRACE_EXTRA_CHARS) {
                                trace.take(MAX_TRACE_EXTRA_CHARS) +
                                    "\n…（已截断，完整堆栈见 crash 目录的 txt）"
                            } else {
                                trace
                            },
                        ),
                )
            }

            // 保留原行为，但不再让系统弹「屡次停止运行」
            if (previous != null) {
                runCatching { previous.uncaughtException(thread, throwable) }
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    private fun persist(context: Context, trace: String) {
        val stamp = System.currentTimeMillis()

        // 1) 应用私有目录（一定可写）
        val internal = File(context.filesDir, "crash").apply { mkdirs() }
        File(internal, "last.txt").writeText(trace)
        File(internal, "crash-$stamp.txt").writeText(trace)
        prune(internal, prefix = "crash-")

        // 2) 外部私有目录（文件管理器可见，无需额外权限）
        context.getExternalFilesDir(null)?.let { dir ->
            val external = File(dir, "crash").apply { mkdirs() }
            File(external, "yieyu-crash-$stamp.txt").writeText(trace)
            prune(external, prefix = "yieyu-crash-")
        }
    }

    private fun prune(dir: File, prefix: String) {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".txt")
        }?.sortedByDescending { it.lastModified() } ?: return
        files.drop(MAX_CRASH_FILES).forEach { runCatching { it.delete() } }
    }
}
