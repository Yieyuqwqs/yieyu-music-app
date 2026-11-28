package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File

/**
 * 全局崩溃捕获：保存堆栈到文件 + 拉起全屏崩溃页显示堆栈。
 * 文件位置（可直接用文件管理器拿到）：
 *   /sdcard/Android/data/com.yieyu.musicplayer/files/crash/  （每个崩溃一个 txt）
 *   /data/data/com.yieyu.musicplayer/files/crash/last.txt
 */
object CrashHandler {

    private const val TAG = "yieyu-crash"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val trace = buildString {
                appendLine("tid=${thread.name}")
                appendLine("time=${System.currentTimeMillis()}")
                appendLine(Log.getStackTraceString(throwable))
                appendLine("---- startup trace ----")
                appendLine(StartupTracer.trail())
            }

            Log.e(TAG, trace)
            runCatching { persist(appContext, trace) }
            runCatching {
                appContext.startActivity(
                    Intent(appContext, CrashActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        .putExtra(CrashActivity.EXTRA_TRACE, trace),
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

        // 2) 外部私有目录（文件管理器可见，无需额外权限）
        context.getExternalFilesDir(null)?.let { dir ->
            val external = File(dir, "crash").apply { mkdirs() }
            File(external, "yieyu-crash-$stamp.txt").writeText(trace)
        }
    }
}
