package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.MvStream
import com.yieyu.core.domain.model.Song

/** MV 取链：只认这首歌的官方 MV，查不到返回 null 如实说没有，不拿别的版本凑。 */
interface MvRepository {

    suspend fun mvFor(song: Song): MvStream?
}
