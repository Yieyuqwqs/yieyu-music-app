package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.nativebridge.NativeVocoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 高质量变速/变调处理器：C++ 相位声码器（[NativeVocoder]），
 * 在处理器链中与 Media3 Sonic 二选一（路由见 [YieyuAudioProcessorChain]）。 */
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

    /** 高质量路由是否被请求（链下发）。默认 false：configure 不建 native 内核，默认播放路径零声码器成本；
     * 开启时按最近一次 configure 的格式补建，关闭时释放。格式未到时只记意图。 */
    @Volatile
    private var hqWanted: Boolean = false

    @Volatile
    private var configuredFormat: AudioProcessor.AudioFormat? = null

    private val kernelLock = Any()

    fun setHqWanted(wanted: Boolean) {
        hqWanted = wanted
        wanted.takeUnless { it }?.let {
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
        core.takeIf { it.isReady } ?: run {
            core.close()
            return false
        }
        vocoder = core
        core.setSpeedPitch(speed, pitchRatio)
        return true
    }

    /** 链下发：speed 0.5-2.0、pitchRatio ±6 半音；中性值使本处理器停用 */
    fun setSpeedPitch(newSpeed: Float, newPitchRatio: Float) {
        listOf(newSpeed, newPitchRatio).takeIf { values ->
            values.all { it.isFinite() }
        } ?: return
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
        val format = inputAudioFormat.takeIf {
            it.encoding == C.ENCODING_PCM_16BIT &&
                it.channelCount in 1..2 && it.sampleRate > 0
        } ?: run {
            configuredFormat = null
            setUsable(false)
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configuredFormat = format
        // 默认关：不建 native 内核。返回输入格式保持链格式一致，
        // isActive 因 usable=false 恒停用，sink 整段跳过。
        val ready = hqWanted.takeIf { it }?.let {
            synchronized(kernelLock) { createVocoderLocked(format) }
        }
        setUsable(ready == true)
        return ready?.takeIf { it }?.let { format }
            ?: hqWanted.takeUnless { it }?.let { format }
            ?: AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val core = vocoder
        val channels = inputAudioFormat.channelCount
        core?.takeIf { usable && channels > 0 } ?: run {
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
            consumed.takeIf { it > 0 }?.let {
                inputBuffer.position(inputBuffer.position() + it * frameBytes)
                remainingFrames -= it
            }
            producedFrames += pullInto(core, output, producedFrames, channels)
            // push 不动且 pull 也排不出：内核状态异常，剩余输入直传保声音
            // （速度暂时不对好过静音/卡死；下一次 flush 会清状态）
            consumed.takeIf { it == 0 }?.let {
                val tailBytes = remainingFrames * frameBytes
                tailBytes.takeIf { output.remaining() >= it }?.let {
                    val limit = inputBuffer.limit()
                    inputBuffer.limit(inputBuffer.position() + it)
                    output.put(inputBuffer)
                    inputBuffer.limit(limit)
                    producedFrames += remainingFrames
                }
                inputBuffer.position(inputBuffer.limit())
                remainingFrames = 0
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
        val core = vocoder?.takeIf { usable } ?: return
        val channels = inputAudioFormat.channelCount
            .takeIf { it > 0 } ?: return
        val frameBytes = channels * 2
        core.finish()
        // 尾巴上界：延迟线内容按最慢速度排空
        val output = replaceOutputBuffer(OUTPUT_SLACK_FRAMES * 2 * frameBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
        var producedFrames = 0
        var pulled = 1
        while (!core.ended() && pulled > 0 &&
            output.remaining() >= frameBytes
        ) {
            pulled = pullInto(core, output, producedFrames, channels)
            producedFrames += pulled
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
        var pulled = 1
        var capacityFrames = output.capacity() / frameBytes - offsetFrames
        while (capacityFrames > 0 && pulled > 0) {
            output.position((offsetFrames + total) * frameBytes)
            output.limit(output.capacity())
            pulled = core.pull(output, capacityFrames)
                .coerceIn(0, capacityFrames)
            total += pulled
            capacityFrames = output.capacity() / frameBytes - offsetFrames - total
        }
        return total
    }

    /** push 需要 direct 小端缓冲：上游输出通常就是；解码器直喂的 heap/大端缓冲先拷进复用
     * scratch（稳态零分配，只在容量不足时扩）。 */
    private fun ensureDirectChunk(
        input: ByteBuffer,
        frames: Int,
        frameBytes: Int,
    ): ByteBuffer {
        input.takeIf { it.isDirect && it.order() == ByteOrder.LITTLE_ENDIAN }
            ?.let { return it }
        val bytes = frames * frameBytes
        val scratch = scratchIn?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .also { scratchIn = it }
        scratch.clear()
        val duplicate = input.duplicate()
        duplicate.limit(input.position() + bytes)
        scratch.put(duplicate)
        scratch.flip()
        return scratch
    }

    private fun setUsable(value: Boolean) {
        value.takeUnless { it == usable }?.let {
            usable = it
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
