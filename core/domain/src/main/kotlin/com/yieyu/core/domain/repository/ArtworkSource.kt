package com.yieyu.core.domain.repository

/**
 * 封面原始字节的来源。
 *
 * 约定（实现方必须遵守，否则会拖垮播放）：
 * - **有上限、有超时**：超限直接放弃，不要"先下完再判断"
 * - **失败返回 null，不抛异常**：少一张图不影响出声
 * - **自己不做缓存**：缓存归调用方，实现不需要知道磁盘布局
 */
interface ArtworkSource {

    /** 取一个封面 URL 的原始字节（JPEG/PNG/WebP）；失败或超限返回 null。 */
    suspend fun fetch(url: String): ByteArray?
}
