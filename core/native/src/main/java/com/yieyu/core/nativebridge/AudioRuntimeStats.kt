package com.yieyu.core.nativebridge

import java.util.concurrent.atomic.AtomicLong

/**
 * 真实播放链路的运行时快照（音频线程写，任意线程读）。
 *
 * ## 为什么要有这个东西
 * 之前的自检报告只是**直接调用原生模块**来测：
 * 就算播放器压根没把抽头接进链路，"模块能跑"依然会 PASS ——
 * 上次"没声音却显示一切正常"就是这种假绿灯。
 *
 * 所以这里记录的是**真实链路发生过的事**：
 * queueInput 被调用过几次、最后一块多大、EQ/味精到底有没有真的下发、
 * 处理耗时多少。自检报告读它，才能回答"链路在不在跑"。
 *
 * ## 线程约定
 * 音频线程只做原子自增/写 volatile 字段，不加锁、不分配。
 */
object AudioRuntimeStats {

    /** queueInput 被调用的次数（0 = 链路根本没接上） */
    val queueCalls = AtomicLong(0L)

    /**
     * 音频会话被成功重建的次数（换歌/seek/切采样率都会重建；
     * tap 创建失败不计数，避免误报链路健康）。
     * 稳定性长跑时这个数和"切歌次数"应当同量级；远大于它说明有东西在反复重建管道
     * （那是卡顿与电量的常见来源），远小于它说明会话没跟着重建（音效会失效）。
     */
    val sessionsCreated = AtomicLong(0L)

    /** 上一次升频是否真的开着（0 = 关；让自检行能看出"升了没升"） */
    @Volatile
    var hiresRate: Int = 0


    /** 通过链路送出的总字节数 */
    val bytesTotal = AtomicLong(0L)

    /** 抽头是否已配置且就绪（tap 创建失败/不支持格式时为 false） */
    @Volatile
    var configured: Boolean = false

    @Volatile
    var sampleRate: Int = 0

    @Volatile
    var channels: Int = 0

    /** 抽头会话是否可用（so + 会话都就绪） */
    @Volatile
    var tapReady: Boolean = false

    /** 最近一块的字节数 */
    @Volatile
    var lastBlockBytes: Int = 0

    /** 最近一次 configure 的调试行 */
    @Volatile
    var lastConfigureLine: String = ""

    /** 抽头熔断（抛异常后停用） */
    @Volatile
    var broken: Boolean = false

    /** 最近一次异常信息 */
    @Volatile
    var lastError: String = ""

    /** setter 被抽头拒绝/抛异常的累计次数（设置没下发下去的证据） */
    val setterFailures = AtomicLong(0L)

    /** 熔断并记录原因（自检报告靠 [broken] 判断，不能只改处理器内部状态） */
    fun markBroken(error: String) {
        lastError = error
        broken = true
    }

    /** 新抽头就绪 / reset / 不支持格式时清除熔断标记 */
    fun clearBroken() {
        broken = false
    }

    // ---- 最近一次采样到的处理耗时（每 64 块采一次，避免热路径开销）----
    @Volatile
    var blocksSampled: Long = 0L

    @Volatile
    var lastNs: Long = 0L

    @Volatile
    var avgNs: Long = 0L

    @Volatile
    var maxNs: Long = 0L

    @Volatile
    var overBudget: Int = 0

    @Volatile
    var budgetNs: Long = 0L

    /** 一行摘要，给日志/界面用 */
    fun summary(): String = buildString {
        append("queueCalls=").append(queueCalls.get())
        append(" bytes=").append(bytesTotal.get())
        append(" ready=").append(tapReady)
        append(" broken=").append(broken)
        append(" last=").append(lastNs / 1000).append("us")
        append(" max=").append(maxNs / 1000).append("us")
        append(" overBudget=").append(overBudget)
    }
}
