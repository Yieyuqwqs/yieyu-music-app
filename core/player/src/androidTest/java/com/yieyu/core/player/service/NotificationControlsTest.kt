package com.yieyu.core.player.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.collect.ImmutableList
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.player.R
import com.yieyu.core.player.artwork.ArtworkCache
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 媒体通知是**系统 MediaStyle 标准件**，不是自绘版式。
 *
 * 为什么必须有这条仪器测试：通知长什么样编译期看不见，旧自绘版式就是
 * 在"代码看起来接了"的状态下丑了很久（写死深蓝底、顶掉 MediaStyle、
 * 进度/收藏恒隐藏）。这里把标准件的契约钉死：
 * 1. 三动作齐全且顺序为上一首/播放暂停/下一首，紧凑态全显示
 * 2. 没有自绘 RemoteViews（contentView/bigContentView 为 null）
 * 3. 文案层级：歌名标题、歌手正文、专辑副行；锁屏可见；colorized
 * 4. 小图标是单色音符 vector，不是系统旧 ic_media 图标
 * 5. metadata 带封面字节时有大图（largeIcon）
 * 6. 点通知主体能回到 App（sessionActivity 契约）
 */
@RunWith(AndroidJUnit4::class)
class NotificationControlsTest {

    private lateinit var context: Context
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        context = instrumentation.targetContext
        onMain {
            player = ExoPlayer.Builder(context).build()
            // 必须给会话设 sessionActivity，通知主体的点击才有去处。
            // 真机上这个值由 PlaybackService 设（带 EXTRA_OPEN_PLAYER）；
            // 测试跑在库模块里没有可启动的 Activity，放一个广播 PI 占位——
            // 验的是"provider 有没有把 sessionActivity 用上"。
            session = MediaSession.Builder(context, player)
                .setSessionActivity(broadcastPending(0L))
                .build()
            player.setMediaItem(mediaItem(artworkData = null))
            player.prepare()
        }
    }

    @After
    fun tearDown() {
        onMain {
            session.release()
            player.release()
        }
    }

    @Test
    fun notification_hasThreeMediaActionsInOrder() {
        val notification = buildNotification()
        assertEquals(
            "通知必须有「上一首 / 播放暂停 / 下一首」三个动作",
            3,
            notification.actions?.size ?: 0,
        )
        assertEquals(
            listOf("上一首", "播放", "下一首"),
            notification.actions.map { it.title.toString() },
        )
        assertArrayEquals(
            "紧凑态必须三动作全显示（0,1,2）",
            intArrayOf(0, 1, 2),
            notification.extras.getIntArray("android.compactActions"),
        )
    }

    @Test
    fun notification_isSystemMediaStyleNotRemoteViews() {
        val notification = buildNotification()
        assertNull("不许再自绘 RemoteViews 顶掉 MediaStyle", notification.contentView)
        assertNull("不许再自绘展开态 RemoteViews", notification.bigContentView)
        assertEquals(Notification.CATEGORY_TRANSPORT, notification.category)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        assertTrue(
            "colorized 必须开启（封面取色背景）",
            notification.extras.getBoolean("android.colorized"),
        )
        assertTrue("强调色不能是 0", notification.color != 0)
    }

    @Test
    fun notification_textHierarchyTitleArtistAlbum() {
        val notification = buildNotification()
        assertEquals("测试曲", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("测试歌手", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals("测试专辑", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
    }

    @Test
    fun notification_smallIconIsMonochromeNote() {
        val notification = buildNotification()
        assertEquals(
            "小图标必须是自绘单色音符 vector",
            R.drawable.ic_notification_music_note,
            notification.smallIcon.resId,
        )
    }

    @Test
    fun notification_withArtworkData_hasLargeIcon() {
        onMain {
            player.setMediaItem(mediaItem(artworkData = pngBytes()))
            player.prepare()
        }
        val notification = buildNotification()
        assertNotNull("metadata 带封面字节时必须有大图 largeIcon", notification.getLargeIcon())
    }

    @Test
    fun contentIntent_usesSessionActivity() {
        val notification = buildNotification()
        assertNotNull("provider 没把 sessionActivity 用上：点通知主体回不到 App", notification.contentIntent)
    }

    // ---------------------------------------------------------------- 工具

    private fun mediaItem(artworkData: ByteArray?): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle("测试曲")
            .setDisplayTitle("测试曲")
            .setArtist("测试歌手")
            .setAlbumArtist("测试歌手")
            .setSubtitle("测试歌手")
            .setAlbumTitle("测试专辑")
            .setDurationMs(240_000L)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        artworkData?.let { metadata.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        return MediaItem.Builder()
            .setMediaId("test-song")
            .setUri("https://example.com/test.mp3")
            .setMediaMetadata(metadata.build())
            .build()
    }

    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFFB03030.toInt())
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    /** 在主线程执行并等结果（Instrumentation.runOnMainSync 不返回值，只能借壳） */
    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            }
        }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun broadcastPending(code: Long): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.ACTION_TOGGLE)
        return PendingIntent.getBroadcast(
            context,
            code.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(): Notification = onMain {
        val provider = YieyuMediaNotificationProvider(
            context,
            ArtworkCache(File(context.cacheDir, "artwork-notification-test")),
            object : ArtworkSource {
                override suspend fun fetch(url: String): ByteArray? = null
            },
        )
        val actionFactory = object : MediaNotification.ActionFactory {
            override fun createMediaAction(
                mediaSession: MediaSession,
                icon: IconCompat,
                title: CharSequence,
                command: Int,
            ): NotificationCompat.Action = mediaAction(icon, title, command)

            // media3 1.4.1 的 ActionFactory 有四个抽象成员（文档看着只有两个）。
            // 测试只需要能让 provider 造出通知，自定义动作一律返回同一个占位动作。
            override fun createCustomAction(
                mediaSession: MediaSession,
                icon: IconCompat,
                title: CharSequence,
                customAction: String,
                extras: Bundle,
            ): NotificationCompat.Action = mediaAction(icon, title, customAction.hashCode())

            override fun createCustomActionFromCustomCommandButton(
                mediaSession: MediaSession,
                customCommandButton: CommandButton,
            ): NotificationCompat.Action =
                mediaAction(null, "自定义", customCommandButton.hashCode())

            override fun createMediaActionPendingIntent(
                mediaSession: MediaSession,
                command: Long,
            ): PendingIntent = broadcastPending(command)

            private fun mediaAction(
                icon: IconCompat?,
                title: CharSequence,
                code: Int,
            ): NotificationCompat.Action {
                val safeIcon = icon ?: IconCompat.createWithResource(
                    context,
                    R.drawable.ic_notification_play,
                )
                return NotificationCompat.Action.Builder(safeIcon, title, broadcastPending(code.toLong())).build()
            }
        }
        val callback = object : MediaNotification.Provider.Callback {
            override fun onNotificationChanged(notification: MediaNotification) = Unit
        }
        provider.createNotification(
            session,
            ImmutableList.of<CommandButton>(),
            actionFactory,
            callback,
        ).notification
    }
}
