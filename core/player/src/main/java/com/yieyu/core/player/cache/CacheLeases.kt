package com.yieyu.core.player.cache

/**
 * 缓存条目租约注册表（ManagedCacheDirectory 式）：正在被使用
 * （播放命中离线文件、封面展示中）的条目持有租约，clear/evict/
 * remove 撞上已租约条目不硬删——标记 pending-delete，租约归零
 * 后再删。正在播的歌被淘汰抽掉文件、正在展示的封面被清缓存
 * 抽掉图，都是这类竞态，租约是结构解法而不是调用方自觉避让。
 *
 * 语义钉死四条：
 * - 引用计数：同键多份租约，最后一份释放才执行 pending；
 * - 幂等释放：重复 close 不扣计数，计数永不为负，也吃不掉
 *   后来者的租约；
 * - 重新获取取消 pending：条目在释放前被重新用上（重播/
 *   重新展示），旧删除令作废，不删新一代；
 * - 同键重新落盘（音质升级重缓存/封面重下）由落盘方调
 *   [cancelPending]，旧 pending 不删新文件。
 *
 * 线程：全部 synchronized；pending 动作在锁外执行（删文件
 * 不占注册表锁，动作里再 acquire 也不会死锁）。
 */
class CacheLeases {

    /** 一份租约：持有期间对应条目文件不会被删；用完 close */
    inner class Lease internal constructor(private val key: String) : AutoCloseable {
        private var closed = false

        override fun close() {
            val actions = synchronized(this@CacheLeases) {
                if (closed) {
                    emptyList()
                } else {
                    closed = true
                    releaseLocked(key)
                }
            }
            actions.forEach { it() }
        }
    }

    private data class Pending(
        val keys: Set<String>,
        /** 单键删除令的键；多键等待（如删旧目录）为 null，不被重获取取消 */
        val singleKey: String?,
        val action: () -> Unit,
    )

    private val counts = mutableMapOf<String, Int>()
    private val pending = mutableListOf<Pending>()

    /** 获取 [key] 的租约；同时作废该键尚未执行的单键 pending-delete */
    @Synchronized
    fun acquire(key: String): Lease {
        counts[key] = (counts[key] ?: 0) + 1
        pending.removeAll { it.singleKey == key }
        return Lease(key)
    }

    @Synchronized
    fun count(key: String): Int = counts[key] ?: 0

    @Synchronized
    fun isLeased(key: String): Boolean = count(key) > 0

    /**
     * 删除 [key] 对应文件：没租约立刻删返回 true；有租约挂
     * pending-delete 返回 false，归零时执行。同键重复登记只留
     * 最新一份（旧令指向的可能已是上一代文件）。
     */
    fun deleteWhenUnleased(key: String, action: () -> Unit): Boolean =
        enqueueOrRun(setOf(key), key, action)

    /**
     * 等 [keys] 全部归零后执行 [action]（迁移后删旧目录：旧目录
     * 里任一首还在播就不能删）。全无租约立刻执行返回 true。
     * 多键等待不被单键重获取取消——新位置的同名条目用的是
     * 带目录作用域的新键，与旧目录删除令无关。
     */
    fun runWhenUnleased(keys: Set<String>, action: () -> Unit): Boolean =
        enqueueOrRun(keys, null, action)

    /**
     * 单键/多键共用入队口径：全无租约锁外立刻执行；有租约挂
     * pending。单键重复登记只留最新一份（旧令指向的可能已是
     * 上一代文件），多键等待不被单键重获取取消。
     */
    private fun enqueueOrRun(
        keys: Set<String>,
        singleKey: String?,
        action: () -> Unit,
    ): Boolean {
        val runNow = synchronized(this) {
            val ready = keys.all { count(it) == 0 }
            pending.removeAll {
                !ready && singleKey != null && it.singleKey == singleKey
            }
            pending += listOf(Pending(keys, singleKey, action))
                .filterNot { ready }
            ready
        }
        listOf(action).filter { runNow }.forEach { it() }
        return runNow
    }

    /** 作废 [key] 的单键 pending-delete（同键新一代文件已落盘时调） */
    @Synchronized
    fun cancelPending(key: String) {
        pending.removeAll { it.singleKey == key }
    }

    /** 释放一份计数，返回因此变为可执行的 pending 动作 */
    private fun releaseLocked(key: String): List<() -> Unit> {
        val next = ((counts[key] ?: 0) - 1).coerceAtLeast(0)
        next.takeIf { it > 0 }?.let { counts[key] = it }
            ?: counts.remove(key)
        val ready = pending.filter { entry ->
            entry.keys.all { (counts[it] ?: 0) == 0 }
        }
        pending.removeAll(ready)
        return ready.map { it.action }
    }
}
