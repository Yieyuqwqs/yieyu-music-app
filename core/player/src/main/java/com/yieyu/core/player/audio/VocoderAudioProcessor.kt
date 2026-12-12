package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.nativebridge.NativeVocoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 高质量变速/变调处理器：C++ 相位声码器（[NativeVocoder]），
 * 在处理器链中与 Media3 Sonic 二选一（路由见 [YieyuAudioProcessorChain]）。
 *
 * 为什么不用 Sonic 就够了：Sonic 是时域 WSOLA，低延迟但音乐上易颤音、
 * 变调大时谐波结构散。相位声码器频域拉伸 + 重采样搬音高，音色保持
 * 明显更好，代价是固定延迟约一个 FFT 窗（44.1/48k 约 93/85ms）
 * 与鼓点瞬态轻微涂抹。开关在倍速/变调同一入口里，UI 如实标注取舍。
 *
 * 契约要点（与 Sonic 同构，sink 靠它算进度）：
 * - 只在 speed/pitch 非中性时 [isActive]；中性时 sink 整段跳过本处理器，
 *   零延迟逐字节直通（不是「处理了但没改」）；
 * - queueInput 消费全部输入、产出变长输出（变速的本质），
 *   内部 push/pull 循环排空，环满背压不丢样本；
 * - queueEndOfStream 排空尾巴，总产出收敛到输入/speed（时长精确）；
 * - flush（seek/切歌）清延迟线/相位/OLA，上一首尾巴串不到下一首；
 * - 进度语义与 Sonic 一致：链 getMediaDuration(playout)=playout×speed，
 *   position 始终是媒体时间，歌词时钟不用改，只有听感晚约 93ms。
 *
 * 格式：只收 PCM16 1-2 声道（与 Sonic 同约束）；其它格式返回 NOT_SET
 * 自我停用，链据此回退 Sonic，不假装高质量生效。
 */
class VocoderAudioProcessor : BaseAudioProcessor() {

    @Volatile
    private var speed: Float = 1f

    @Volatile
    private var pitchRatio: Float = 1f

    /** 内核已按当前格式建好（链路由决策用；未 configure 前为 false） */
    @Volatile
    var usable: Boolean = false
        private set

    /** 可用性变化回调（configure 成功/失败时链重新路由 Sonic/声码器） */
    @Volatile
    var onUsabilityChanged: (() -> Unit)? = null

    @Volatile
    private var vocoder: NativeVocoder? = null
    private var scratchIn: ByteBuffer? = null

    /**
     * 高质量路由是否被请求（链下发）。默认 false：configure 不建
     * native 内核，默认播放路径零声码器成本；开启时按最近一次
     * configure 的格式补建，关闭时释放。格式未到时只记意图。
     */
    @Volatile
    private var hqWanted: Boolean = false

    @Volatile
    private var configuredFormat: AudioProcessor.AudioFormat? = null

    private val kernelLock = Any()

    fun setHqWanted(wanted: Boolean) {
        hqWanted = wanted
        if (!wanted) {
            synchronized(kernelLock) { releaseVocoderLocked() }
            setUsable(false)
            return
        }
        val format = configuredFormat ?: return
        val ready = synchronized(kernelLock) {
            vocoder != null || createVocoderLocked(format)
        }
        setUsable(ready)
    }

    /** kernelLock 内调用；建好后发布 usable（回调在锁外触发） */
    private fun createVocoderLocked(format: AudioProcessor.AudioFormat): Boolean {
        val core = NativeVocoder(format.sampleRate, format.channelCount)
        if (!core.isReady) {
            core.close()
            return false
        }
        vocoder = core
        core.setSpeedPitch(speed, pitchRatio)
        return true
    }

    /** 链下发：speed 0.5-2.0、pitchRatio ±6 半音；中性值使本处理器停用 */
    fun setSpeedPitch(newSpeed: Float, newPitchRatio: Float) {
        if (!newSpeed.isFinite() || !newPitchRatio.isFinite()) return
        speed = newSpeed.coerceIn(NativeVocoder.MIN_SPEED, NativeVocoder.MAX_SPEED)
        pitchRatio = newPitchRatio.coerceIn(
            NativeVocoder.MIN_PITCH,
            NativeVocoder.MAX_PITCH,
        )
        vocoder?.setSpeedPitch(speed, pitchRatio)
    }

    override fun isActive(): Boolean =
        super.isActive() && usable && (speed != 1f || pitchRatio != 1f)

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        synchronized(kernelLock) { releaseVocoderLocked() }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount !in 1..2 ||
            inputAudioFormat.sampleRate <= 0
        ) {
            configuredFormat = null
            setUsable(false)
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configuredFormat = inputAudioFormat
        if (!hqWanted) {
            // 默认关：不建 native 内核。返回输入格式保持链格式一致，
            // isActive 因 usable=false 恒停用，sink 整段跳过。
            setUsable(false)
            return inputAudioFormat
        }
        val ready = synchronized(kernelLock) {
            createVocoderLocked(inputAudioFormat)
        }
        if (!ready) {
            setUsable(false)
            return AudioProcessor.AudioFormat.NOT_SET
        }
        setUsable(true)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val core = vocoder
        val channels = inputAudioFormat.channelCount
        if (core == null || !usable || channels <= 0) {
            // 不该被 sink 调用（isActive=false 时跳过）；真发生了就字节直传保声音
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        val frameBytes = channels * 2
        val inputFrames = inputBuffer.remaining() / frameBytes
        // 输出上界：0.5 倍速稳态产出 2×输入 + 延迟线排空余量
        val output = replaceOutputBuffer((inputFrames * 2 + OUTPUT_SLACK_FRAMES) * frameBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
        var producedFrames = 0

        // push/pull 交替排空：push 环满返回部分消费，pull 腾空后再喂剩余，
        // 输入必须全部消费（AudioProcessor 契约），一个样本都不丢。
        var remainingFrames = inputFrames
        while (remainingFrames > 0) {
            val chunk = ensureDirectChunk(inputBuffer, remainingFrames, frameBytes)
            val consumed = core.push(chunk, remainingFrames)
                .coerceIn(0, remainingFrames)
            if (consumed > 0) {
                inputBuffer.position(inputBuffer.position() + consumed * frameBytes)
                remainingFrames -= consumed
            }
            producedFrames += pullInto(core, output, producedFrames, channels)
            if (consumed == 0) {
                // push 不动且 pull 也排不出：内核状态异常，剩余输入直传保声音
                // （速度暂时不对好过静音/卡死；下一次 flush 会清状态）
                val tailBytes = remainingFrames * frameBytes
                if (output.remaining() >= tailBytes) {
                    val limit = inputBuffer.limit()
                    inputBuffer.limit(inputBuffer.position() + tailBytes)
                    output.put(inputBuffer)
                    inputBuffer.limit(limit)
                    producedFrames += remainingFrames
                }
                inputBuffer.position(inputBuffer.limit())
                break
            }
        }
        // 非整帧尾字节：契约要求消费到 limit，丢弃不足一帧的残字节
        // （上游处理器都产整帧，这里只是防契约违约卡死 sink）
        inputBuffer.position(inputBuffer.limit())
        producedFrames += pullInto(core, output, producedFrames, channels)
        output.position(producedFrames * frameBytes)
        output.flip()
    }

    override fun onQueueEndOfStream() {
        val core = vocoder ?: return
        if (!usable) return
        val channels = inputAudioFormat.channelCount
        if (channels <= 0) return
        val frameBytes = channels * 2
        core.finish()
        // 尾巴上界：延迟线内容按最慢速度排空
        val output = replaceOutputBuffer(OUTPUT_SLACK_FRAMES * 2 * frameBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
        var producedFrames = 0
        while (!core.ended()) {
            val pulled = pullInto(core, output, producedFrames, channels)
            if (pulled == 0) break
            producedFrames += pulled
            if (output.remaining() < frameBytes) break
        }
        output.position(producedFrames * frameBytes)
        output.flip()
    }

    override fun onFlush() {
        // seek/切歌：延迟线/相位/OLA 全清，上一段尾巴不串到下一段
        vocoder?.reset()
    }

    override fun onReset() {
        synchronized(kernelLock) { releaseVocoderLocked() }
        configuredFormat = null
        setUsable(false)
    }

    /** 从内核 pull 到输出缓冲 [offsetFrames] 处，返回本次产出帧数 */
    private fun pullInto(
        core: NativeVocoder,
        output: ByteBuffer,
        offsetFrames: Int,
        channels: Int,
    ): Int {
        val frameBytes = channels * 2
        var total = 0
        while (true) {
            val capacityFrames = output.capacity() / frameBytes - offsetFrames - total
            if (capacityFrames <= 0) break
            output.position((offsetFrames + total) * frameBytes)
            output.limit(output.capacity())
            val pulled = core.pull(output, capacityFrames)
                .coerceIn(0, capacityFrames)
            if (pulled == 0) break
            total += pulled
        }
        return total
    }

    /**
     * push 需要 direct 小端缓冲：上游输出通常就是；解码器直喂的
     * heap/大端缓冲先拷进复用 scratch（稳态零分配，只在容量不足时扩）。
     */
    private fun ensureDirectChunk(
        input: ByteBuffer,
        frames: Int,
        frameBytes: Int,
    ): ByteBuffer {
        if (input.isDirect && input.order() == ByteOrder.LITTLE_ENDIAN) {
            return input
        }
        val bytes = frames * frameBytes
        var scratch = scratchIn
        if (scratch == null || scratch.capacity() < bytes) {
            scratch = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
            scratchIn = scratch
        }
        scratch.clear()
        val duplicate = input.duplicate()
        duplicate.limit(input.position() + bytes)
        scratch.put(duplicate)
        scratch.flip()
        return scratch
    }

    private fun setUsable(value: Boolean) {
        if (usable != value) {
            usable = value
            onUsabilityChanged?.invoke()
        }
    }

    /** kernelLock 内调用 */
    private fun releaseVocoderLocked() {
        vocoder?.close()
        vocoder = null
        scratchIn = null
    }

    private companion object {
        /** 输出余量帧：覆盖延迟线（4096）按 0.5 倍速排空 + 块间抖动 */
        const val OUTPUT_SLACK_FRAMES = 16_384
    }
}
