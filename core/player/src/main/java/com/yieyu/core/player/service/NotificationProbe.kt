package com.yieyu.core.player.service

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock

/**
 * 通知栏有没有真的把通知挂上去——**可判读**，不靠截图猜。
 *
 * ## 为什么需要
 * 真机上出现过"歌在放、自检行一切正常、通知栏里却没有这条媒体通知"。
 * 那种情况下能看到的只有一张下拉通知栏的截图，而"没有"这件事在截图里
 * 和"被用户划掉了""被免打扰吞了""服务没起来"长得一模一样。
 *
 * 这里把三件事记成一行字，塞进音频自检行：
 * - `ntf=1/0`：系统当前**确实**持有我们的通知（`activeNotifications` 只返回本应用的）
 * - `nerr=`：上一次构建通知抛的异常（有的话）
 * - `nago=`：距上次成功构建通知多久（毫秒）
 *
 * 判读方式：
 * - `ntf=1` → 通知在，看不到就是被划掉或被系统 UI 折叠
 * - `ntf=0 nerr=-` → 我们压根没构建过（服务没起来 / 没走前台）
 * - `ntf=0 nerr=Xxx` → 构建抛异常，异常名直接指出断点
 * - `ntf=0 ch=none` → **渠道被用户关死了**（已自动删掉重建一次，`rch` 会计数）
 * - `ntf=0 perm=off` → 系统里把本应用通知整体关了（用户要去设置里开，代码无能为力）
 */
object NotificationProbe {

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastBuiltAt: Long = 0L

    /** 渠道迁移/自愈次数 */
    private val channelResets = java.util.concurrent.atomic.AtomicInteger(0)

    /** 通知构建成功一次 */
    fun noteBuilt() {
        lastBuiltAt = SystemClock.elapsedRealtime()
        lastError = null
    }

    /** 通知构建抛异常 */
    fun noteError(error: Throwable) {
        lastError = error.javaClass.simpleName + ":" + (error.message ?: "-")
    }

    /** 渠道被关成"无"，自愈重建了一次 */
    fun noteChannelReset() {
        channelResets.incrementAndGet()
    }

    /** PlaybackService 是否活着（服务不活 = 通知永远不会出现） */
    @Volatile
    private var serviceRunning: Boolean = false

    /** 最后一次 startService 抛的异常 */
    @Volatile
    private var startFailure: String? = null

    /** 会话当前连着的 controller 数量（0 = 没有任何 controller 连进来，media3 就不会管通知） */
    @Volatile
    private var controllerCount: Int = 0

    /** 会话连上 controller 后回报 */
    fun noteControllers(count: Int) {
        controllerCount = count
    }

    /** 服务生命周期回报；起来了就清掉旧的启动失败，别长期报假故障 */
    fun noteServiceRunning(running: Boolean) {
        serviceRunning = running
        if (running) {
            startFailure = null
        } else {
            controllerCount = 0
        }
    }

    fun isServiceRunning(): Boolean = serviceRunning

    /** 拉起服务失败（比如被系统限制后台启动） */
    fun noteServiceStartFailure(error: Throwable) {
        startFailure = error.javaClass.simpleName + ":" + (error.message ?: "-")
    }

    /** `RUNNING` / `STOPPED`，拉起失败时带原因 */
    fun serviceStateText(): String {
        val state = if (serviceRunning) "RUNNING" else "STOPPED"
        val failure = startFailure ?: return state
        return state + "(" + failure.take(40) + ")"
    }

    /** 自愈次数（0 表示渠道一直正常） */
    fun channelResetCount(): Int = channelResets.get()

    /** 异常文本（没有就返回 "-"） */
    fun lastErrorText(): String = lastError ?: "-"

    /** 系统里是否真的挂着我们的媒体通知 */
    fun isPosted(context: Context, notificationId: Int): Boolean = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        manager.activeNotifications?.any { it.id == notificationId } == true
    }.getOrDefault(false)

    /**
     * 一行诊断：`ntf=1 ch=low perm=ok nerr=- nago=123ms rch=0`
     *
     * - `ch=` 渠道 importance 缩写（none = 渠道被关死，通知永远不显示）
     * - `perm=` 应用级通知开关（off = 系统里把本应用通知关了，与渠道无关）
     * - `rch=` 渠道自愈次数（>0 说明用户关过，已自动重建一次）
     */
    fun summary(context: Context, notificationId: Int = YieyuMediaNotificationProvider.NOTIFICATION_ID): String {
        val posted = isPosted(context, notificationId)
        val ago = if (lastBuiltAt == 0L) -1L else SystemClock.elapsedRealtime() - lastBuiltAt
        val channel = ChannelGuard.currentLabel(context, YieyuMediaNotificationProvider.CHANNEL_ID)
        val permitted = if (ChannelGuard.notificationsEnabled(context)) "ok" else "off"
        return "svc=" + serviceStateText() +
            " ctl=" + controllerCount +
            " ntf=" + (if (posted) 1 else 0) +
            " ch=" + channel +
            " perm=" + permitted +
            " nerr=" + lastErrorText().take(60) +
            " nago=" + (if (ago < 0) "-" else ago.toString() + "ms") +
            " rch=" + channelResets.get()
    }
}
