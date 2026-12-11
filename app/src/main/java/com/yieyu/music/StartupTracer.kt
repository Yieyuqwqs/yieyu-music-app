package com.yieyu.music

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动阶段打点：把「走到了哪一步」写进文件。
 * 即使崩溃发生在 JVM 级、堆栈来不及捕获，也能看到最后到达的阶段。
 *
 * 所有入口共用一把锁：SimpleDateFormat 不是线程安全的，
 * 多线程同时打点会把时间戳写乱、甚至丢行。
 */
object StartupTracer {

    private val lock = Any()
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var file: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            file = runCatching {
                val dir = File(context.filesDir, "crash").apply { mkdirs() }
                File(dir, "startup-trace.txt")
            }.getOrNull()
            runCatching { file?.writeText("") }
        }
        mark("Application.onCreate")
    }

    fun mark(step: String) {
        synchronized(lock) {
            runCatching {
                file?.appendText("[${formatter.format(Date())}] $step\n")
            }
        }
    }

    fun trail(): String = synchronized(lock) {
        runCatching { file?.readText().orEmpty() }.getOrDefault("")
    }
}
