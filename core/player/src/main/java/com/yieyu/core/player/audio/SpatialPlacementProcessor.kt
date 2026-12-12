package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.domain.model.SpatialParams
import com.yieyu.core.domain.model.SpatialPlacementLogic
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 空间声场手动定位处理器：用户拖动声源位置（左右/前后），
 * 这里按 [SpatialPlacementLogic] 的参数做双耳近似渲染——
 * 声像 + ITD 双耳时差 + 头影低通 + 距离增益/变暗 +
 * 早期反射抽头 + 脑后双耳趋同。不是 HRTF 卷积（那是头追链），
 * 界面如实标注实现方式。
 *
 * 跟手不掉帧：参数逐采样一阶平滑（拖动时无拉链噪声、无爆音），
 * 每帧只是几次浮点运算 + 环形缓冲读写，零分配（缓冲 configure 时备好）。
 * 关闭或居中原样且平滑已收敛时整段字节直通，零音染零开销。
 *
 * 只收 PCM16 1–2 声道（sink 已关 float 输出）；其它格式 NOT_SET 旁路，
 * [active] 如实暴露，不假装生效。
 */
class SpatialPlacementProcessor : BaseAudioProcessor() {

    /** 最近一次 configure 是否真的在渲染（格式不支持时 false） */
    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    private var enabled: Boolean = false

    /** USB DAC 直通旁路：configure 返回 NOT_SET 整段跳过（切换时播放器 seek 重建管道） */
    @Volatile
    var bypass: Boolean = false

    @Volatile
    private var target: SpatialParams = SpatialParams()

    // 平滑后的当前参数（音频线程独占读写）
    private var curLeftGain = 1f
    private var curRightGain = 1f
    private var curLeftLowpass = 1f
    private var curRightLowpass = 1f
    private var curReflection = 0f
    private var curMonoBlend = 0f

    // 低通状态
    private var lpLeft = 0f
    private var lpRight = 0f

    // 延时环形缓冲（ITD + 早期反射共用）：左右声道 + 单声道反射源
    private var ringLeft = FloatArray(0)
    private var ringRight = FloatArray(0)
    private var ringMono = FloatArray(0)
    private var ringPos = 0

    /** 反射尾巴的衰减包络：关掉后等尾巴静了才直通，不切尾巴 */
    private var tailLevel = 0f

    private var leftover = ByteArray(0)

    /** 设置定位（UI 线程调）：立即生效，音频线程逐采样平滑跟上 */
    fun setPlacement(enabled: Boolean, x: Float, y: Float) {
        setParams(if (enabled) SpatialPlacementLogic.params(x, y) else SpatialParams())
    }

    /**
     * 直接下发合成后的双耳参数（手动锚点 × 头部追踪相对方位 ×
     * 个人 HRTF 独占 ITD/头影的合成在 HeadTrackingLogic.solveSpatialChain）。
     * 中性参数即直通，与 setPlacement(false, …) 等价。
     */
    fun setParams(params: SpatialParams) {
        target = params
        enabled = !params.isTransparent
    }

    /**
     * 真旁路：立体声 + 参数中性且平滑/反射尾巴已收敛时整段停用，
     * sink 跳过 queueInput（与声码器中性停用同一契约），默认关
     * 不再每块分配+拷贝。单声道必须保持激活：configure 声明的
     * 输出是立体声，跳过会让单声道字节被下游按立体声误读。
     * 开启/拖动时下一块即激活，跟手不变。
     */
    override fun isActive(): Boolean {
        if (!super.isActive() || !active) return false
        if (inputAudioFormat.channelCount == 1) return true
        if (bypass) return false
        return enabled || !isSettledTransparent()
    }

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        leftover = ByteArray(0)
        if (bypass) {
            active = false
            return AudioProcessor.AudioFormat.NOT_SET
        }
        active = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2 &&
            inputAudioFormat.sampleRate > 0
        if (!active) return AudioProcessor.AudioFormat.NOT_SET
        // 环形缓冲按最大反射延时备：29ms + ITD 余量，192k 下约 6k 采样
        val needed = (inputAudioFormat.sampleRate * MAX_DELAY_MS / 1_000f)
            .roundToInt() + 64
        if (ringLeft.size < needed) {
            ringLeft = FloatArray(needed)
            ringRight = FloatArray(needed)
            ringMono = FloatArray(needed)
        } else {
            ringLeft.fill(0f)
            ringRight.fill(0f)
            ringMono.fill(0f)
        }
        ringPos = 0
        lpLeft = 0f
        lpRight = 0f
        tailLevel = 0f
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            C.ENCODING_PCM_16BIT,
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // 旁路切换到管道重建之间：立体声可逐字节直通；单声道已配置成立体声输出，
        // 只能等 seek 重建（播放器切换旁路时立即 seek，窗口极短）
        if (bypass && inputAudioFormat.channelCount == 2) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        if (!active) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val sampleRate = inputAudioFormat.sampleRate
        val frameBytes = 2 * channels
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = if (leftover.isEmpty()) incoming else leftover + incoming
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)

        // 直通快路径：目标中性、平滑收敛、反射尾巴已静。
        // 单声道输入不能直通（输出恒立体声，要复制声道）。
        if (channels == 2 && isSettledTransparent()) {
            // 直通期间清掉滤波/尾巴状态，重新开启时不带旧残响
            lpLeft = 0f
            lpRight = 0f
            tailLevel = 0f
            val out = replaceOutputBuffer(frames * 4)
            out.put(joined, 0, frames * 4)
            out.flip()
            return
        }

        val params = target
        // 平滑系数：时间常数约 30ms，拖动跟手又不拉链
        val smooth = 1f - kotlin.math.exp(-1f / (sampleRate * 0.03f))
        val leftDelaySamples =
            (params.leftDelayMs * sampleRate / 1_000f).roundToInt()
        val rightDelaySamples =
            (params.rightDelayMs * sampleRate / 1_000f).roundToInt()
        val tapSamples = REFLECTION_TAPS_MS.map {
            (it * sampleRate / 1_000f).roundToInt()
        }
        val ringSize = ringLeft.size

        val out = replaceOutputBuffer(frames * 4)
        out.order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        repeat(frames) {
            val rawLeft = readShortLe(joined, offset).toFloat()
            val rawRight = if (channels == 2) {
                readShortLe(joined, offset + 2).toFloat()
            } else {
                rawLeft
            }
            offset += frameBytes

            curLeftGain += smooth * (params.leftGain - curLeftGain)
            curRightGain += smooth * (params.rightGain - curRightGain)
            curLeftLowpass += smooth * (params.leftLowpass - curLeftLowpass)
            curRightLowpass += smooth * (params.rightLowpass - curRightLowpass)
            curReflection += smooth * (params.reflectionGain - curReflection)
            curMonoBlend += smooth * (params.monoBlend - curMonoBlend)

            // 脑后趋同：双耳内容向单声道靠
            val mono = (rawLeft + rawRight) * 0.5f
            val blendLeft = rawLeft + (mono - rawLeft) * curMonoBlend
            val blendRight = rawRight + (mono - rawRight) * curMonoBlend

            // 头影/距离低通
            lpLeft += curLeftLowpass * (blendLeft - lpLeft)
            lpRight += curRightLowpass * (blendRight - lpRight)

            // 写环形缓冲后按 ITD 读出
            ringLeft[ringPos] = lpLeft
            ringRight[ringPos] = lpRight
            ringMono[ringPos] = mono
            val delayedLeft = ringLeft[(ringPos - leftDelaySamples).mod(ringSize)]
            val delayedRight = ringRight[(ringPos - rightDelaySamples).mod(ringSize)]

            // 早期反射：左右错开的延时抽头模拟房间反射（声源越靠后越明显）
            var reflectionLeft = 0f
            var reflectionRight = 0f
            if (curReflection > 0.001f) {
                reflectionLeft = (
                    ringMono[(ringPos - tapSamples[0]).mod(ringSize)] * 0.5f +
                        ringMono[(ringPos - tapSamples[2]).mod(ringSize)] * 0.25f
                    ) * curReflection
                reflectionRight = (
                    ringMono[(ringPos - tapSamples[1]).mod(ringSize)] * 0.35f +
                        ringMono[(ringPos - tapSamples[3]).mod(ringSize)] * 0.18f
                    ) * curReflection
            }
            tailLevel = maxOf(
                abs(reflectionLeft),
                abs(reflectionRight),
                tailLevel * TAIL_DECAY,
            )
            ringPos = (ringPos + 1) % ringSize

            val outLeft = delayedLeft * curLeftGain + reflectionLeft
            val outRight = delayedRight * curRightGain + reflectionRight
            out.putShort(clampShort(outLeft))
            out.putShort(clampShort(outRight))
        }
        out.flip()
    }

    override fun onFlush() {
        leftover = ByteArray(0)
        ringLeft.fill(0f)
        ringRight.fill(0f)
        ringMono.fill(0f)
        ringPos = 0
        lpLeft = 0f
        lpRight = 0f
        tailLevel = 0f
    }

    override fun onReset() {
        leftover = ByteArray(0)
        active = false
        tailLevel = 0f
    }

    private fun isSettledTransparent(): Boolean {
        if (!target.isTransparent) return false
        return abs(curLeftGain - 1f) < EPSILON &&
            abs(curRightGain - 1f) < EPSILON &&
            abs(curLeftLowpass - 1f) < EPSILON &&
            abs(curRightLowpass - 1f) < EPSILON &&
            curReflection < EPSILON &&
            curMonoBlend < EPSILON &&
            tailLevel < TAIL_QUIET
    }

    private fun clampShort(value: Float): Short =
        value.roundToInt().coerceIn(-32_768, 32_767).toShort()

    private fun readShortLe(bytes: ByteArray, offset: Int): Short =
        ((bytes[offset].toInt() and 0xFF) or
            (bytes[offset + 1].toInt() shl 8)).toShort()

    private companion object {
        /** 环形缓冲覆盖的最大延时（反射最远抽头 29ms + 余量） */
        const val MAX_DELAY_MS = 34f

        /** 早期反射抽头延时（毫秒）：左右错开 */
        val REFLECTION_TAPS_MS = listOf(11f, 17f, 23f, 29f)

        const val EPSILON = 0.002f
        const val TAIL_DECAY = 0.9995f
        const val TAIL_QUIET = 8f
    }
}
