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
}
