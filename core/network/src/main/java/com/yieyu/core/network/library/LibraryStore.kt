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
import kotlinx.coroutines.runBlocking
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

    private val _snapshot = MutableStateFlow(readFromDisk())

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
     * 启动时同步读一次。
     *
     * 为什么敢在这里 runBlocking：这是一份来源单一、体积很小（几 KB～几十 KB）的本地文件，
     * 正常耗时个位数毫秒。但**必须带超时兜底**——如果磁盘正在被别的进程锁住或者文件坏了，
     * 卡住主线程的代价远大于"这次先显示空库"。
     */
    // selfcheck-allow: main-thread-blocking 启动期一次性读本地库，带 2s 超时兜底。
    // 已知债务（PLAN P4-3）：首帧仍可能在冷启动时等磁盘，之后要改成"先空库、异步补数据"。
    private fun readFromDisk(): LibrarySnapshot = runBlocking {

        val raw = runCatching {
            withTimeoutOrNull(BOOT_TIMEOUT_MS) {
                context.libraryDataStore.data.first()[KEY_LIBRARY]
            }
        }.getOrNull()
        LibraryCodec.decode(raw)
    }

    private companion object {
        const val BOOT_TIMEOUT_MS = 2_000L
        val KEY_LIBRARY = stringPreferencesKey("library_json_v1")
    }
}
