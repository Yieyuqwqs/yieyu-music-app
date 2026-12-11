package com.yieyu.core.ui

import android.content.Context
import coil.imageLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 图片缓存清理入口（设置页用） */
@Singleton
class ImageLoaderHolder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun clear() {
        context.imageLoader.memoryCache?.clear()
        context.imageLoader.diskCache?.clear()
    }

    /** Coil 磁盘缓存占用字节（设置页统计用；拿不到就 0，不编造） */
    fun diskCacheSizeBytes(): Long =
        runCatching { context.imageLoader.diskCache?.size ?: 0L }.getOrDefault(0L)
}
