package com.yieyu.core.domain.util

/**
 * 播放通知与界面之间的 Intent extra 契约。
 *
 * 写的一端在 core/player 的 PlaybackService，读的一端在 app 的 MainActivity，
 * 两边共同依赖的最下层是 domain，键名放这里只有一份。
 */
object PlaybackIntents {

    /** 通知点击带此 extra（true）= 打开播放页；MainActivity 消费后应清掉 */
    const val EXTRA_OPEN_PLAYER = "open_player"
}
