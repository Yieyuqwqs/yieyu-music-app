package com.yieyu.music.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 桌面小组件入口：封面 + 歌名/歌手 + 当前歌词行 + 上一首/播放暂停/下一首，
 * 点本体进播放页。渲染与节流都在 [NowPlayingWidgetUpdater]，
 * 这里只把系统生命周期转过去：
 * - onEnabled（放上第一个）：开始观察并推一帧；
 * - onUpdate（开机恢复/尺寸变化/系统要求）：推当前状态一帧；
 * - onDisabled（移除最后一个）：停观察。
 *
 * updatePeriodMillis=0（见 widget_now_playing_info.xml）：
 * 不靠周期唤醒，更新由播放状态/歌词行变化驱动。
 */
@AndroidEntryPoint
class NowPlayingWidgetProvider : AppWidgetProvider() {

    @Inject
    lateinit var updater: NowPlayingWidgetUpdater

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        updater.start()
        updater.refreshNow()
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        updater.refreshNow()
    }

    override fun onDisabled(context: Context) {
        updater.stop()
        super.onDisabled(context)
    }
}
