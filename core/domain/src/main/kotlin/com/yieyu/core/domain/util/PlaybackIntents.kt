package com.yieyu.core.domain.util

/** 播放通知与界面之间的 Intent extra 契约。 */
object PlaybackIntents {

    /** 通知点击带此 extra（true）= 打开播放页；MainActivity 消费后应清掉 */
    const val EXTRA_OPEN_PLAYER = "open_player"
}
