package com.yieyu.music

import com.yieyu.core.domain.repository.BackupPreview
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


/** 备份预览清单文案：固定行 + 条件行声明式清单（顺序即展示顺序）。尾换行与旧 buildString 一致：
 * 每行 appendLine 结尾，唯视频壁纸行是 append 无尾换行。 */
internal fun backupPreviewText(preview: BackupPreview): String {
    fun has(label: String, present: Boolean): String =
        "$label ${"有".takeIf { present } ?: "无"}"
    val lines = buildList {
        add(
            "导出于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                .format(Date(preview.exportedAtMs)),
        )
        add("收藏 ${preview.favoriteCount} 首")
        add("歌单 ${preview.playlistCount} 个（共 ${preview.playlistSongCount} 首）")
        add("最近播放 ${preview.recentCount} 条")
        add("均衡预设 ${preview.eqPresetCount} 组")
        add("搜索历史 ${preview.searchHistoryCount} 条")
        add(
            "${has("主题参数", preview.hasTheme)} · " +
                "${has("播放设置", preview.hasPlaybackSettings)} · " +
                has("界面/桌面歌词设置", preview.hasExtraSettings),
        )
        preview.desktopLyricStyleLabel?.let { label ->
            add("桌面歌词版式 $label（含对齐/第二行设置）")
        }
        addAll(
            listOf(
                (preview.focusRecordCount > 0) to
                    "番茄专注记录 ${preview.focusRecordCount} 条（含专注设置）",
                preview.hasDataUsageHistory to
                    "流量历史聚合 有（覆盖恢复时整体替换）",
                preview.hasSensorSettings to "敲击切歌/空间声场设置 有",
                preview.hasAdvancedAudioSettings to
                    "高级音效（头追踪/个人HRTF/动态范围扩展/房间EQ/IR来源） 有",
                (!preview.hasAdvancedAudioSettings && preview.hasPlaybackSettings) to
                    "高级音效 备份里没有（旧备份），覆盖恢复保留本机这组设置",
                (preview.roomProfileCount > 0) to
                    "房间声学档案 ${preview.roomProfileCount} 个",
                (preview.importedIrCount > 0) to
                    "导入 IR 文件 ${preview.importedIrCount} 个（已内嵌，恢复按原样写回）",
                (preview.importedIrSkippedCount > 0) to
                    "另有 ${preview.importedIrSkippedCount} 个导入 IR 超过备份上限，未随备份走",
                preview.hasSmartAlarmSettings to
                    "智能缓存/音乐闹钟/歌词校准/录音格式设置 有",
                (preview.downloadedFontCount > 0) to
                    "已下载字体记录 ${preview.downloadedFontCount} 款" +
                    "（文件不随备份走，恢复后需重新下载）",
                preview.hasVideoWallpaper to
                    "备份时用了视频壁纸（文件不随备份走，恢复保留本机壁纸）",
            ).filter { (present, _) -> present }.map { (_, line) -> line },
        )
    }
    return lines.joinToString(
        "\n",
        postfix = "".takeIf { preview.hasVideoWallpaper } ?: "\n",
    )
}
