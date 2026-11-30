package com.yieyu.core.network.library

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yieyu.core.domain.model.LibrarySnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** 单一 DataStore 实例：整个进程只能有一个，否则第二个人打开会抛 IllegalStateException */
private val Context.libraryDataStore: DataStore<Preferences> by preferencesDataStore(name = "yieyu_library")

/**
 * 用户库的落盘层。
 *
 * 读写策略（这是本类的全部设计）：
 * - **读**：启动时一次同步读盘（很小的一份 JSON，几 KB），之后只读内存；
 * - **写**：同步改内存 → 立刻让 UI 看到 → 后台串行落盘。
 *   落盘用 [writeMutex] 串行化，避免两次快速点击互相覆盖（"收藏后又取消"变成只存一半）；
 * - **容错**：读失败/超时 → 用空库继续跑，不清盘；写失败 → 吞掉异常，内存态不回滚
 *   （用户看到的还是他刚点的结果，下次成功写入即可自愈）。
 */
@Singleton
class LibraryStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

    // 启动时不再同步读盘：那份"几 KB 的 JSON"在冷启动首帧上仍然是一次磁盘等待，
    // 而主线程等盘就是"点了没反应"的源头之一（规则 26 监控的正是这个）。
    // 现在先给空库让首帧立刻画出来，读盘在 IO 线程补上。
    private val _snapshot = MutableStateFlow(LibrarySnapshot())

    /** 读盘完成信号：写盘前要等它，否则可能拿空库覆盖磁盘上的老数据 */
    private val loadGate = kotlinx.coroutines.CompletableDeferred<LibrarySnapshot>()

    init {
        scope.launch {
            val disk = runCatching { readFromDiskSuspend() }.getOrDefault(LibrarySnapshot())
            // 读盘期间用户可能已经操作过（收藏/播放记录）：两边取并集，谁都不丢
            val merged = LibraryCodec.merge(disk, _snapshot.value)
            _snapshot.value = merged
            loadGate.complete(disk)
            if (merged != disk) persist(merged)
        }
    }


    /** UI 订阅这个；永远是最新内存态 */
    val snapshot: StateFlow<LibrarySnapshot> = _snapshot.asStateFlow()

    /**
     * 同步更新内存态，异步落盘。所有业务写入口都走这里，保证"内存—磁盘—UI"三者顺序一致。
     */
    fun update(transform: (LibrarySnapshot) -> LibrarySnapshot) {
        val next = _snapshot.updateAndGet { LibraryCodec.sanitize(transform(it)) }
        scope.launch { persist(next) }
    }

    private suspend fun persist(target: LibrarySnapshot) {
        writeMutex.withLock {
            // 先确保盘上的老数据已经并进来，再落盘；否则冷启动瞬间的第一次点击
            // 会用"只有一条收藏"的空库覆盖掉整个用户库（真丢数据，不只是显示问题）
            if (!loadGate.isCompleted) {
                val disk = loadGate.await()
                _snapshot.value = LibraryCodec.merge(disk, _snapshot.value)
            }
            // 只写"最新"就行：UI 已经看到的内存态才是真相，落后的中间态没必要写盘
            val latest = _snapshot.value

            runCatching {
                context.libraryDataStore.edit { prefs ->
                    prefs[KEY_LIBRARY] = LibraryCodec.encode(latest)
                }
            }
        }
        // 落盘失败不抛给调用方：本地库坏了不能连累首页
        Unit
    }

    /**
     * 读一次磁盘（**只在 IO 线程调用**，由 init 里的协程触发）。
     *
     * 以前这里是 runBlocking：虽然只有几 KB、正常几毫秒，但那是一次真实的主线程磁盘等待，
     * 冷启动首帧会被它拖住 —— 就是"点了没反应"的来源之一。
     * 现在改成异步：首帧先画空库，数据到了自动刷新（StateFlow 会推给 UI）。
     * 超时兜底保留：磁盘被锁住时先用空库继续跑，不卡任何东西。
     */
    private suspend fun readFromDiskSuspend(): LibrarySnapshot {
        val raw = runCatching {
            withTimeoutOrNull(BOOT_TIMEOUT_MS) {
                context.libraryDataStore.data.first()[KEY_LIBRARY]
            }
        }.getOrNull()
        return LibraryCodec.decode(raw)
    }


    private companion object {
        const val BOOT_TIMEOUT_MS = 2_000L
        val KEY_LIBRARY = stringPreferencesKey("library_json_v1")
    }
}
