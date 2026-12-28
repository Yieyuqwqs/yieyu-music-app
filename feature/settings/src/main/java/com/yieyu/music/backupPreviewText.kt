package com.yieyu.music

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.yieyu.core.player.service.ChannelGuard
import com.yieyu.core.player.service.YieyuMediaNotificationProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yieyu.core.customsource.di.CustomSourceEntryPoint
import com.yieyu.core.customsource.ui.CustomSourceSettingsPage
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DownloadNameTemplate
import com.yieyu.core.domain.util.RomBackgroundGuide
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.CapsuleRadio
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.highlightClickable
import androidx.compose.foundation.clickable
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.EntryPointAccessors
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.tr
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsToggleRow
import com.yieyu.core.ui.SettingsTechField
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.settingsErrorMessage
import com.yieyu.core.player.LocalSong
import com.yieyu.core.player.LocalMusicViewModel
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle
import com.yieyu.core.domain.util.readBytesCapped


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
