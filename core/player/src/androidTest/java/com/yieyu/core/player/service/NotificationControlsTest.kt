package com.yieyu.core.player.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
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
import com.yieyu.core.player.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 通知栏控制是**真的接上了**，不是"代码看起来接了"。
 *
 * 为什么必须有这条仪器测试：
 * - 自绘 RemoteViews 里 `R.id` 写错**编译期不报**，要等通知栏 inflate 时才炸；
 *   表现是"通知消失"或系统提示"该应用的通知无法显示"，静态检查抓不到。
 * - 按钮的 PendingIntent 有没有挂上，也只有把布局真的 inflate 出来才看得见。
 * - 开发机看不到状态栏，只能让模拟器替我们看。
 *
 * 覆盖四件事：
 * 1. 通知有三个动作（上一首 / 播放暂停 / 下一首）
 * 2. 自绘版式能真的 inflate（id 全对、资源全在）
 * 3. 三个按钮都挂了点击处理（否则点了没反应，用户以为播放器坏了）
 * 4. 点通知主体能回到 App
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
            // 真机上这个值由 PlaybackService 设（打开 App 的 PendingIntent）；
            // 测试跑在**库模块**里，没有可启动的 Activity，所以这里放一个广播 PI 占位——
            // 这条用例验的是"provider 有没有把 sessionActivity 用上"，不是系统会不会启动 App。
            session = MediaSession.Builder(context, player)
                .setSessionActivity(broadcastPending(0L))
                .build()
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId("test-song")
                    .setUri("https://example.com/test.mp3")
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("测试曲")
                            .setArtist("测试歌手")
                            .build(),
                    )
                    .build(),
            )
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
    fun notification_hasThreeMediaActions() {
        val notification = buildNotification()
        assertEquals(
            "通知必须有「上一首 / 播放暂停 / 下一首」三个动作",
            3,
            notification.actions?.size ?: 0,
        )
    }

    @Test
    fun selfDrawnLayout_inflatesWithoutCrash() {
        val notification = buildNotification()
        assertNotNull("自绘版式没生效（可能退回标准 MediaStyle 了）", notification.contentView)
        // 真正的 inflate：id 写错 / 资源缺失都会在这里炸
        assertNotNull("自绘版式 inflate 失败", inflate(notification))
    }

    @Test
    fun allThreeButtons_haveClickHandlers() {
        val inflated = inflate(buildNotification())
        val ids = mapOf(
            "上一首" to R.id.yieyu_prev,
            "播放暂停" to R.id.yieyu_toggle,
            "下一首" to R.id.yieyu_next,
        )
        ids.forEach { (name, id) ->
            val button: View? = inflated.findViewById(id)
            assertNotNull("布局里找不到「$name」按钮（id=$id）", button)
            assertTrue("「$name」按钮没有点击处理，点了不会有反应", button!!.hasOnClickListeners())
        }
    }

    @Test
    fun contentIntent_usesSessionActivity() {
        val notification = buildNotification()
        assertNotNull("provider 没把 sessionActivity 用上：点通知主体回不到 App", notification.contentIntent)
    }

    // ---------------------------------------------------------------- 工具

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

    private fun inflate(notification: Notification): View {
        val remoteViews = notification.contentView ?: error("没有自绘版式")
        val root = FrameLayout(context)
        return onMain { remoteViews.apply(context, root) }
    }

    private fun buildNotification(): Notification = onMain {
        val provider = YieyuMediaNotificationProvider(context)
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
            ): PendingIntent = broadcastPending(command.toInt().toLong())

            private fun mediaAction(
                icon: IconCompat?,
                title: CharSequence,
                code: Int,
            ): NotificationCompat.Action {
                val safeIcon = icon ?: IconCompat.createWithResource(context, android.R.drawable.ic_media_play)
                return NotificationCompat.Action.Builder(safeIcon, title, broadcastPending(code.toLong())).build()
            }
        }
        val callback = object : MediaNotification.Provider.Callback {
            // 注意参数类型是 MediaNotification，不是 Notification——
            // 写成 Notification 编译器只会说"不实现抽象成员"，很容易看歪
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
