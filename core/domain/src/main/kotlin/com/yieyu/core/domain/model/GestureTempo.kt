package com.yieyu.core.domain.model

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A 线纯逻辑：摇一摇切歌 / 耳机断开暂停续播 / 隔空挥手 / 变速训练。
 *
 * 全部是无 Android 依赖的状态机/函数，传感器、相机、音频路由的
 * 接线在 app 层控制器；这里只做「喂样本 → 判定」，方便单测把
 * 防误触形态钉死（走路、放桌子、光线突变都不该误触发）。
 */

// ------------------------------------------------------------------ 摇一摇

/** 摇一摇灵敏度：数值是线性加速度峰值门槛（m/s²），越低越灵敏 */
enum class ShakeSensitivity(val label: String, val threshold: Float) {
    LOW("低", 18f),
    MEDIUM("中", 14f),
    HIGH("高", 10f),
}

/**
 * 摇一摇检测（喂加速度计原始值，含重力）。
 *
 * 摇的物理形态是**往复振荡**，不是单次冲量，这里逐项用上：
 *
 * 1. **峰值门槛远高于走路**：走路线性加速度峰值通常 <6 m/s²，
 *    中档门槛 14；放桌子的顿挫只有一个峰；
 * 2. **至少 3 个峰且方向交替反转**（相邻峰方向余弦 < -0.3）：
 *    往—返—往才算摇，单次碰撞/回弹（同向或弱峰）过不了；
 * 3. **峰间隔 80–380ms、峰宽有限**：持续推挤/宽峰直接作废；
 * 4. **起始前相对平静**（前 600ms 幅值 < 门槛 60%）：跑步等
 *    持续剧烈运动里不攒序列；走路幅值低，不影响边走边摇；
 * 5. 触发后 1.5s 冷却，一次摇不会连切。
 *
 * 重力低通估计同 [TapSkipDetector]；采样节拍不假设固定。
 */
class ShakeSkipDetector(sensitivity: ShakeSensitivity = ShakeSensitivity.MEDIUM) {

    var sensitivity: ShakeSensitivity = sensitivity
        set(value) {
            field = value
            reset()
        }

    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var gravityReady = false
    private var lastSampleMs: Long? = null

    /** 近 ~1.2 秒幅值历史（起始平静判定），有界小表 */
    private val history = ArrayDeque<Pair<Long, Float>>()

    // 当前峰跟踪
    private var peakStartMs: Long? = null
    private var peakMaxMs = 0L
    private var peakMaxMag = 0f
    private var peakVecX = 0f
    private var peakVecY = 0f
    private var peakVecZ = 0f

    /** 已确认的交替峰序列（时刻 + 方向向量 + 峰值） */
    private data class SwingPeak(
        val atMs: Long,
        val x: Float,
        val y: Float,
        val z: Float,
        val mag: Float,
    )

    private val sequence = ArrayDeque<SwingPeak>()
    private var suppressedUntilMs = 0L
    private var cooldownUntilMs = 0L

    fun reset() {
        gravityReady = false
        lastSampleMs = null
        history.clear()
        peakStartMs = null
        sequence.clear()
        suppressedUntilMs = 0L
        cooldownUntilMs = 0L
    }

    /** 喂一个采样；返回 true = 刚确认一次摇一摇（调用方切歌） */
    fun onSample(nowMs: Long, x: Float, y: Float, z: Float): Boolean {
        (x.isFinite() && y.isFinite() && z.isFinite()).takeIf { it }
            ?: return false
        gravityReady.takeIf { it } ?: run {
            gravityX = x; gravityY = y; gravityZ = z
            gravityReady = true
            lastSampleMs = nowMs
            return false
        }
        val dtMs = (nowMs - (lastSampleMs ?: nowMs)).coerceIn(1L, 200L)
        lastSampleMs = nowMs

        val lx = x - gravityX
        val ly = y - gravityY
        val lz = z - gravityZ
        val mag = sqrt(lx * lx + ly * ly + lz * lz)

        val alpha = dtMs.toFloat() / (dtMs + GRAVITY_TAU_MS)
        gravityX += alpha * (x - gravityX)
        gravityY += alpha * (y - gravityY)
        gravityZ += alpha * (z - gravityZ)

        history.addLast(nowMs to mag)
        while (history.isNotEmpty() && nowMs - history.first().first > HISTORY_MS) {
            history.removeFirst()
        }

        val threshold = sensitivity.threshold
        val fallLevel = threshold * FALL_RATIO

        // 序列过期：摇到一半停下，旧峰不攒着等下一次
        sequence.lastOrNull()
            ?.takeIf { nowMs - it.atMs > MAX_INTERVAL_MS + MAX_PEAK_MS }
            ?.let { sequence.clear() }

        // 未在峰内：只负责起峰（过门槛且不在抑制/冷却期），不起峰就等下一采样
        val peakStart = peakStartMs ?: run {
            val canStart = mag >= threshold &&
                nowMs >= suppressedUntilMs && nowMs >= cooldownUntilMs
            canStart.takeIf { it }?.let {
                peakStartMs = nowMs
                peakMaxMs = nowMs
                peakMaxMag = mag
                peakVecX = lx; peakVecY = ly; peakVecZ = lz
            }
            return false
        }

        (mag > peakMaxMag).takeIf { it }?.let {
            peakMaxMag = mag
            peakMaxMs = nowMs
            peakVecX = lx; peakVecY = ly; peakVecZ = lz
        }
        // 宽峰 = 持续推挤/剧烈运动，不是往复摇：作废并抑制
        val widePeak = nowMs - peakStart > MAX_PEAK_MS && mag >= fallLevel
        // 峰值大到不像手摇（撞击/跌落）同样作废抑制；两者共用收尾
        val peakEnded = mag < fallLevel
        when {
            widePeak || (peakEnded && peakMaxMag > MAX_SHAKE_MAG) -> {
                peakStartMs = null
                sequence.clear()
                suppressedUntilMs = nowMs + SUPPRESS_MS
                return false
            }
            !peakEnded -> return false // 还在峰内，等回落
        }
        peakStartMs = null
        return onPeakEnded(nowMs)
    }

    /** 峰作新序列第一峰的前提：起始前相对平静（持续剧烈运动不攒序列） */
    private fun tryStartSequence(peak: SwingPeak) {
        wasCalmBefore(peak.atMs - MAX_PEAK_MS / 2)
            .takeIf { it }?.let { sequence.addLast(peak) }
    }

    private fun onPeakEnded(nowMs: Long): Boolean {
        val peak = SwingPeak(peakMaxMs, peakVecX, peakVecY, peakVecZ, peakMaxMag)
        val previous = sequence.lastOrNull() ?: run {
            tryStartSequence(peak)
            return false
        }
        // 接续条件表：间隔/峰值比/方向反转，三项全过才算往复的下一峰
        val continues = listOf(
            peak.atMs - previous.atMs in MIN_INTERVAL_MS..MAX_INTERVAL_MS,
            peak.mag / previous.mag in MIN_PEAK_RATIO..MAX_PEAK_RATIO,
            directionCosine(previous, peak) <= MAX_REVERSAL_COSINE,
        ).all { it }
        continues.takeIf { it } ?: run {
            // 这一峰不接上一峰：它自己若起始平静，可作新序列第一峰
            sequence.clear()
            tryStartSequence(peak)
            return false
        }
        sequence.addLast(peak)
        (sequence.size >= REQUIRED_PEAKS).takeIf { it } ?: return false
        sequence.clear()
        cooldownUntilMs = nowMs + COOLDOWN_MS
        return true
    }

    /** [peakStartMs] 前约 600ms 幅值是否都在门槛 60% 以下（且历史够长） */
    private fun wasCalmBefore(peakStartMs: Long): Boolean {
        val calmLevel = sensitivity.threshold * CALM_RATIO
        val windowStart = peakStartMs - CALM_WINDOW_MS
        // 窗口 = [起始-600ms, 起始-60ms)：全程低于平静线，且历史覆盖到窗口前段
        val window = history
            .takeWhile { (t, _) -> t < peakStartMs - CALM_GUARD_MS }
            .filter { (t, _) -> t >= windowStart }
        return window.isNotEmpty() &&
            window.all { (_, mag) -> mag < calmLevel } &&
            window.minOf { it.first } <= windowStart + CALM_WINDOW_MS / 3
    }

    private fun directionCosine(a: SwingPeak, b: SwingPeak): Float {
        val aLen = sqrt(a.x * a.x + a.y * a.y + a.z * a.z)
        val bLen = sqrt(b.x * b.x + b.y * b.y + b.z * b.z)
        return (aLen > 0f && bLen > 0f).takeIf { it }
            ?.let { (a.x * b.x + a.y * b.y + a.z * b.z) / (aLen * bLen) }
            ?: 0f
    }

    companion object {
        const val GRAVITY_TAU_MS = 300f
        const val HISTORY_MS = 1_200L
        const val CALM_WINDOW_MS = 600L
        const val CALM_GUARD_MS = 60L
        const val CALM_RATIO = 0.6f
        const val FALL_RATIO = 0.45f
        const val MAX_PEAK_MS = 280L
        const val MIN_INTERVAL_MS = 80L
        const val MAX_INTERVAL_MS = 380L
        const val MIN_PEAK_RATIO = 0.4f
        const val MAX_PEAK_RATIO = 2.5f
        /** 相邻峰方向余弦上限：必须明显反向才算往复 */
        const val MAX_REVERSAL_COSINE = -0.3f
        const val REQUIRED_PEAKS = 3
        const val MAX_SHAKE_MAG = 55f
        const val SUPPRESS_MS = 700L
        const val COOLDOWN_MS = 1_500L
    }
}

// ------------------------------------------------------- 耳机断开暂停/续播

/**
 * 耳机在位判定逻辑（纯状态机）。
 *
 * 平台事实：Android 公开 API 拿不到通用蓝牙耳机的「真入耳」信号
 * （摘下一只但仍连接时系统不通知 App）。能真实拿到的是**音频路由
 * 在位**：耳机断开/入盒/拔线时输出设备消失，重新连接时出现。
 * 本逻辑只对路由在位变化做暂停/续播，界面如实标注这一降级。
 *
 * 规则：
 * - 路由变化先等 [DEBOUNCE_MS] 稳定（蓝牙重连抖动不误判）；
 * - 耳机消失且正在播（或刚被系统 noisy 暂停，[msSincePlaying]
 *   很小）→ 暂停并记 autoPaused；
 * - 耳机回来且 autoPaused、且在 [RESUME_WINDOW_MS] 内、且期间
 *   用户没手动播放/暂停过 → 续播；
 * - 用户手动干预（[onManualPlay]/[onManualPause]）清 autoPaused，
 *   之后耳机回来不擅自续播；手动暂停还压掉紧随其后的 noisy 宽限
 *   判定——先手动暂停、几秒内拔耳机，不许被误认成 noisy 而续播。
 */
class EarPresenceLogic(
    private val debounceMs: Long = DEBOUNCE_MS,
    private val resumeWindowMs: Long = RESUME_WINDOW_MS,
) {
    enum class Action { NONE, PAUSE, RESUME }

    /** 已确认的耳机在位；null = 还没确认过（冷启动不动作） */
    var headsetPresent: Boolean? = null
        private set

    /** 因耳机消失被自动暂停、等耳机回来续播 */
    var autoPaused: Boolean = false
        private set

    private var pendingPresent: Boolean? = null
    private var pendingSinceMs = 0L
    private var autoPausedAtMs = 0L

    /**
     * 用户刚手动暂停：下一次耳机消失时不许走 noisy 宽限
     * （[NOISY_GRACE_MS] 内停播会被误认成系统抢先暂停）。
     * 只压宽限、不压「消失时正在播」——手动暂停后又自己播起来、
     * 播着拔耳机，照常自动暂停+续播。耳机消失判定后即消费。
     */
    private var manualPauseSuppress = false

    fun reset() {
        headsetPresent = null
        autoPaused = false
        pendingPresent = null
        manualPauseSuppress = false
    }

    /**
     * 路由观测（控制器在设备增删/启动时喂当前在位）。
     * [isPlaying] 当前是否在播；[msSincePlaying] 距上次在播多久
     * （系统 noisy 可能抢先暂停，靠它把「刚被系统停」认成在播）。
     * 返回需要执行的动作；去抖未满时返回 NONE，等 [tick] 确认。
     */
    fun onRouteObserved(
        nowMs: Long,
        present: Boolean,
        isPlaying: Boolean,
        msSincePlaying: Long,
    ): Action = when {
        // 与已确认状态一致：没有待确认变化
        present == headsetPresent -> Action.NONE.also { pendingPresent = null }
        // 新变化：记下待确认（冷启动第一次观测直接确认在位，不等去抖、不动作）
        pendingPresent != present -> Action.NONE.also {
            pendingPresent = present
            pendingSinceMs = nowMs
            headsetPresent ?: run {
                headsetPresent = present
                pendingPresent = null
            }
        }
        else -> confirmIfStable(nowMs, isPlaying, msSincePlaying)
    }

    /** 周期调用（控制器定时器）：去抖到期则确认变化并给出动作 */
    fun tick(nowMs: Long, isPlaying: Boolean, msSincePlaying: Long): Action =
        confirmIfStable(nowMs, isPlaying, msSincePlaying)

    private fun confirmIfStable(
        nowMs: Long,
        isPlaying: Boolean,
        msSincePlaying: Long,
    ): Action {
        val pending = pendingPresent ?: return Action.NONE
        (nowMs - pendingSinceMs >= debounceMs).takeIf { it }
            ?: return Action.NONE
        pendingPresent = null
        val wasPresent = headsetPresent
        headsetPresent = pending
        // 冷启动确认 / 与原状态相同：只更新在位，不动作
        (wasPresent != null && wasPresent != pending).takeIf { it }
            ?: return Action.NONE
        return when (pending) {
            false -> onHeadsetGone(nowMs, isPlaying, msSincePlaying)
            true -> onHeadsetBack(nowMs)
        }
    }

    /** 耳机消失：正在播（或刚被系统 noisy 停）才暂停并记续播资格 */
    private fun onHeadsetGone(
        nowMs: Long,
        isPlaying: Boolean,
        msSincePlaying: Long,
    ): Action {
        // 宽限只认系统 noisy：用户刚手动暂停过则不认（见 manualPauseSuppress）
        val noisyGrace = !manualPauseSuppress && msSincePlaying <= NOISY_GRACE_MS
        manualPauseSuppress = false
        return (isPlaying || noisyGrace).takeIf { it }?.let {
            autoPaused = true
            autoPausedAtMs = nowMs
            Action.PAUSE
        } ?: Action.NONE
    }

    /** 耳机回来：自动暂停过且未超续播窗口才续；资格无论如何用掉 */
    private fun onHeadsetBack(nowMs: Long): Action {
        val shouldResume = autoPaused &&
            nowMs - autoPausedAtMs <= resumeWindowMs
        autoPaused = false
        return mapOf(true to Action.RESUME, false to Action.NONE)
            .getValue(shouldResume)
    }

    /** 用户手动播放：自动续播资格作废（他已经自己决定了） */
    fun onManualPlay() {
        autoPaused = false
        manualPauseSuppress = false
    }

    /**
     * 用户手动暂停：清续播资格，并压掉下一次耳机消失的 noisy 宽限。
     * 调用方（控制器）只在「停播且耳机路由还在」时喂这个信号——
     * 路由已消失时的停播分不清是手动还是 noisy，宁可保留宽限。
     */
    fun onManualPause() {
        autoPaused = false
        manualPauseSuppress = true
    }

    companion object {
        const val DEBOUNCE_MS = 800L
        const val RESUME_WINDOW_MS = 10 * 60_000L
        /** 系统 noisy 抢先暂停的宽限：这窗口内停播视为「本来在播」 */
        const val NOISY_GRACE_MS = 3_000L
    }
}

// ---------------------------------------------------------------- 隔空挥手

/** 挥手方向（图像坐标：x 从左到右） */
enum class WaveDirection { LEFT_TO_RIGHT, RIGHT_TO_LEFT }

/**
 * 隔空挥手检测（纯算法，喂降采样灰度帧）。
 *
 * 帧差法：与上一帧逐像素差 > 门槛的像素记为运动像素，算运动
 * 质心 x（归一化 0..1）。挥手 = 质心在 [WINDOW_MS] 内从一侧
 * 区（<0.35 或 >0.65）穿过中区到另一侧区，且每帧运动量在
 * 合理带内：
 * - 运动太少（<0.8% 像素）= 噪声/静止，忽略；
 * - 运动太多（>55%）= 光线突变/手机晃动/整屏变化，作废重置，
 *   不把环境变化误判成手；
 * - 质心必须单调大体朝一个方向走（允许小回退），原地晃手
 *   （质心左右摆但不到对侧区）不触发；
 * - 触发后冷却，挥一次只切一首。
 *
 * 输入帧由控制器降到约 64×48、约 10fps，单帧计算是几千次
 * 整数运算，内存只留上一帧。
 */
class WaveGestureDetector(
    private val diffThreshold: Int = DIFF_THRESHOLD,
) {
    private var previous: IntArray? = null
    private var width = 0
    private var height = 0

    /** 当前挥手轨迹：起始侧（-1 左 / +1 右）与起始时刻、最近质心 */
    private var startSide = 0
    private var startMs = 0L
    private var lastCentroidX = -1f
    private var cooldownUntilMs = 0L

    /** 最近一帧运动像素占比（界面调试/如实反馈用） */
    var lastMotionFraction: Float = 0f
        private set

    fun reset() {
        previous = null
        startSide = 0
        lastCentroidX = -1f
        lastMotionFraction = 0f
    }

    /** 单帧运动量分类：整屏变化 / 静止 / 可能是手 */
    private enum class FrameMotion { OVERLOAD, STILL, ACTIVE }

    private fun classifyMotion(fraction: Float, motionCount: Int): FrameMotion =
        when {
            fraction > MAX_MOTION_FRACTION -> FrameMotion.OVERLOAD
            motionCount == 0 || fraction < MIN_MOTION_FRACTION ->
                FrameMotion.STILL
            else -> FrameMotion.ACTIVE
        }

    private fun clearTrack() {
        startSide = 0
        lastCentroidX = -1f
    }

    /** 以当前帧为新轨迹起点（超时/大幅回退后重新起） */
    private fun restartTrack(side: Int, centroidX: Float, nowMs: Long) {
        startSide = side
        startMs = nowMs
        lastCentroidX = centroidX
    }

    /** 质心所在区：-1 左侧区 / +1 右侧区 / 0 中区 */
    private fun sideOf(centroidX: Float): Int = when {
        centroidX < SIDE_ZONE -> -1
        centroidX > 1f - SIDE_ZONE -> 1
        else -> 0
    }

    /**
     * 喂一帧灰度（0..255，行优先，长度 = [frameWidth]×[frameHeight]）。
     * 返回非 null = 确认一次挥手。
     */
    fun onFrame(
        nowMs: Long,
        gray: IntArray,
        frameWidth: Int,
        frameHeight: Int,
    ): WaveDirection? {
        val frameValid = frameWidth > 0 && frameHeight > 0 &&
            gray.size >= frameWidth * frameHeight
        frameValid.takeIf { it } ?: return null
        val total = frameWidth * frameHeight
        val prev = previous?.takeIf { width == frameWidth && height == frameHeight }
            ?: run {
                previous = gray.copyOf(total)
                width = frameWidth
                height = frameHeight
                return null
            }

        // 运动像素计数 + x 坐标加权和（质心分子）；手写循环零分配
        var motionCount = 0
        var weightedX = 0L
        for (i in 0 until total) {
            (abs(gray[i] - prev[i]) > diffThreshold).takeIf { it }?.let {
                motionCount++
                weightedX += i % frameWidth
            }
        }
        // 上一帧只留一份，逐帧覆盖，不攒帧
        gray.copyInto(prev, 0, 0, total)

        val fraction = motionCount.toFloat() / total
        lastMotionFraction = fraction
        when (classifyMotion(fraction, motionCount)) {
            // 整屏变化：光线/晃动，轨迹作废
            FrameMotion.OVERLOAD -> {
                clearTrack()
                return null
            }
            // 静止：轨迹超时则清掉（挥到一半停住不算）
            FrameMotion.STILL -> {
                val trackExpired = startSide != 0 && nowMs - startMs > WINDOW_MS
                trackExpired.takeIf { it }?.let { clearTrack() }
                return null
            }
            FrameMotion.ACTIVE -> Unit
        }
        (nowMs >= cooldownUntilMs).takeIf { it } ?: return null

        val centroidX = (weightedX.toFloat() / motionCount) /
            (frameWidth - 1).coerceAtLeast(1)
        val side = sideOf(centroidX)

        // 无轨迹：质心进侧区才起轨迹
        (startSide != 0).takeIf { it } ?: run {
            side.takeIf { it != 0 }?.let { restartTrack(it, centroidX, nowMs) }
            return null
        }
        // 太慢 / 大幅反向回退 = 不是一次干脆的挥：以当前帧重新起轨迹
        val progress = (centroidX - lastCentroidX) * -startSide
        val restart = nowMs - startMs > WINDOW_MS || progress < -MAX_BACKTRACK
        restart.takeIf { it }?.let {
            restartTrack(side, centroidX, nowMs)
            return null
        }
        lastCentroidX = centroidX
        // 到达对侧区：确认一次挥手，方向由起始侧查表
        (side == -startSide).takeIf { it } ?: return null
        val direction = DIRECTION_BY_START_SIDE.getValue(startSide)
        clearTrack()
        cooldownUntilMs = nowMs + COOLDOWN_MS
        return direction
    }

    companion object {
        const val DIFF_THRESHOLD = 28
        const val MIN_MOTION_FRACTION = 0.008f
        const val MAX_MOTION_FRACTION = 0.55f
        const val SIDE_ZONE = 0.35f
        const val WINDOW_MS = 1_200L
        const val MAX_BACKTRACK = 0.18f
        const val COOLDOWN_MS = 1_200L

        /** 起始侧 -> 挥手方向 */
        private val DIRECTION_BY_START_SIDE = mapOf(
            -1 to WaveDirection.LEFT_TO_RIGHT,
            1 to WaveDirection.RIGHT_TO_LEFT,
        )
    }
}

// ---------------------------------------------------------------- 变速训练

/**
 * 变速训练（tempo ramp）计划：从 [fromSpeed] 平滑渐变到
 * [toSpeed]，历时 [durationMs]，到点保持目标速度。
 *
 * 曲线用 smoothstep（两端斜率 0）：起步和收尾都不突兀，
 * 练琴/练舞跟拍时速度变化感知最平。速度范围与播放器倍速
 * 一致 0.5–2.0（保调由播放器 Sonic/声码器负责，这里只调度）。
 */
data class TempoRampPlan(
    val fromSpeed: Float,
    val toSpeed: Float,
    val durationMs: Long,
) {
    fun normalized(): TempoRampPlan = TempoRampPlan(
        fromSpeed = fromSpeed.coerceIn(MIN_SPEED, MAX_SPEED),
        toSpeed = toSpeed.coerceIn(MIN_SPEED, MAX_SPEED),
        durationMs = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS),
    )

    /** [elapsedMs] 时刻应下发的速度（到点后恒为目标） */
    fun speedAt(elapsedMs: Long): Float {
        val plan = normalized()
        return when {
            elapsedMs <= 0L -> plan.fromSpeed
            elapsedMs >= plan.durationMs -> plan.toSpeed
            else -> {
                val t = elapsedMs.toFloat() / plan.durationMs
                val eased = t * t * (3f - 2f * t)
                plan.fromSpeed + (plan.toSpeed - plan.fromSpeed) * eased
            }
        }
    }

    fun progressAt(elapsedMs: Long): Float {
        val plan = normalized()
        return (elapsedMs.toFloat() / plan.durationMs).coerceIn(0f, 1f)
    }

    fun isDone(elapsedMs: Long): Boolean = elapsedMs >= normalized().durationMs

    companion object {
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.0f
        const val MIN_DURATION_MS = 10_000L
        const val MAX_DURATION_MS = 30 * 60_000L

        /** 界面可选时长（分钟） */
        val DURATION_OPTIONS_MINUTES = listOf(1, 2, 3, 5, 10, 15)
    }
}

// ------------------------------------------------------------ 设置与备份

/**
 * A 线设置（全部默认关：传感器/相机/路由监听零常驻开销）。
 * 变速训练的计划参数也在这里，方便下次打开沿用。
 */
data class GestureSettings(
    val shakeEnabled: Boolean = false,
    val shakeSensitivity: ShakeSensitivity = ShakeSensitivity.MEDIUM,
    val earPresenceEnabled: Boolean = false,
    /** 隔空手势偏好开关；相机只在本页停留时运行，退出即释放 */
    val airGestureEnabled: Boolean = false,
    val tempoFromSpeed: Float = 0.8f,
    val tempoToSpeed: Float = 1.1f,
    val tempoDurationMinutes: Int = 3,
) {
    fun normalized(): GestureSettings = copy(
        tempoFromSpeed = tempoFromSpeed.coerceIn(
            TempoRampPlan.MIN_SPEED,
            TempoRampPlan.MAX_SPEED,
        ),
        tempoToSpeed = tempoToSpeed.coerceIn(
            TempoRampPlan.MIN_SPEED,
            TempoRampPlan.MAX_SPEED,
        ),
        tempoDurationMinutes = tempoDurationMinutes.coerceIn(1, 30),
    )

    fun tempoPlan(): TempoRampPlan = TempoRampPlan(
        fromSpeed = tempoFromSpeed,
        toSpeed = tempoToSpeed,
        durationMs = tempoDurationMinutes * 60_000L,
    ).normalized()
}

/** 备份编解码：key=value 行文本，解码时逐项清洗，脏数据回默认 */
object GestureSettingsCodec {

    fun encode(settings: GestureSettings): String {
        val s = settings.normalized()
        fun flag(value: Boolean): Int =
            mapOf(true to 1, false to 0).getValue(value)
        return listOf(
            "shake=${flag(s.shakeEnabled)}",
            "shake_sensitivity=${s.shakeSensitivity.name}",
            "ear=${flag(s.earPresenceEnabled)}",
            "air=${flag(s.airGestureEnabled)}",
            "tempo_from=${s.tempoFromSpeed}",
            "tempo_to=${s.tempoToSpeed}",
            "tempo_minutes=${s.tempoDurationMinutes}",
        ).joinToString("\n")
    }

    fun decode(text: String?): GestureSettings {
        val body = text?.takeIf { it.isNotBlank() } ?: return GestureSettings()
        val entries = body.lineSequence()
            .mapNotNull { line ->
                line.indexOf('=').takeIf { it > 0 }?.let { idx ->
                    line.substring(0, idx).trim() to
                        line.substring(idx + 1).trim()
                }
            }
            .toMap()
        fun bool(key: String): Boolean = entries[key] == "1"
        return GestureSettings(
            shakeEnabled = bool("shake"),
            shakeSensitivity = ShakeSensitivity.entries
                .firstOrNull { it.name == entries["shake_sensitivity"] }
                ?: ShakeSensitivity.MEDIUM,
            earPresenceEnabled = bool("ear"),
            airGestureEnabled = bool("air"),
            tempoFromSpeed = entries["tempo_from"]?.toFloatOrNull()
                ?.takeIf { it.isFinite() } ?: 0.8f,
            tempoToSpeed = entries["tempo_to"]?.toFloatOrNull()
                ?.takeIf { it.isFinite() } ?: 1.1f,
            tempoDurationMinutes = entries["tempo_minutes"]?.toIntOrNull() ?: 3,
        ).normalized()
    }
}
