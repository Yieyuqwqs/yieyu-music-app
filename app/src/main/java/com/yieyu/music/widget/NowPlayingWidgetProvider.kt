package com.yieyu.music.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 桌面小组件入口：封面 + 歌名/歌手 + 当前歌词行 + 上一首/播放暂停/下一首，点本体进播放页。 */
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
