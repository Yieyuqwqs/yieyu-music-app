package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.domain.model.ChannelBalanceLogic
import com.yieyu.core.domain.model.MonoMode
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 左右平衡 / 单耳混音处理器，挂在效果抽头之后、升频之前。
 *
 * 常驻激活（PCM16 1–2 声道恒输出立体声）：这样拖平衡滑杆下一块
 * 缓冲就生效、跟手，不需要 seek 重建管道（升频那种做法会顿一下）。
 * 中性（居中 + 单耳关）时立体声输入走逐字节复制快路，样本一个不动；
 * 单声道源复制成双声道（平衡/单耳才有意义，听感不变）。
 *
 * 非 PCM16 / 多声道格式返回 NOT_SET 旁路——sink 已关 float 输出，
 * 解码器给的就是 PCM16；真遇到旁路时 [active] 如实为 false，
 * 界面不假装平衡在生效。混音数学在 domain [ChannelBalanceLogic]。
 */
class ChannelBalanceProcessor : BaseAudioProcessor() {

    @Volatile
    var balance: Float = 0f
        private set

    /** USB DAC 直通旁路：configure 返回 NOT_SET 整段跳过（切换时播放器 seek 重建管道） */
    @Volatile
    var bypass: Boolean = false

    @Volatile
    var monoMode: MonoMode = MonoMode.OFF
        private set

    /** 最近一次 configure 是否真的在处理（旁路时 false） */
    @Volatile
    var active: Boolean = false
        private set

    /** 非整帧尾字节：留到下一块拼齐，丢了会左右错位 */
    private var leftover = ByteArray(0)

    fun set(balance: Float, monoMode: MonoMode) {
        this.balance = ChannelBalanceLogic.clampBalance(balance)
        this.monoMode = monoMode
    }

    /**
     * 真旁路：立体声 + 中性（居中且单耳关）时整段停用，sink
     * 跳过 queueInput，默认状态不再每块拷贝。拖滑杆下一块即
     * 激活，跟手不变。单声道保持激活做声道复制（configure
     * 声明立体声输出，跳过会让下游误读格式）。
     */
    override fun isActive(): Boolean {
        if (!super.isActive() || !active) return false
        if (inputAudioFormat.channelCount == 1) return true
        if (bypass) return false
        return !ChannelBalanceLogic.isNeutral(balance, monoMode)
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
            inputAudioFormat.channelCount in 1..2
        if (!active) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            C.ENCODING_PCM_16BIT,
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // 同 SpatialPlacementProcessor：立体声直通，单声道等 seek 重建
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
        // 中性 + 立体声：逐字节直通，零样本改动（常驻激活的代价只有一次拷贝）
        if (channels == 2 &&
            ChannelBalanceLogic.isNeutral(balance, monoMode) &&
            leftover.isEmpty()
        ) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        val frameBytes = 2 * channels
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = if (leftover.isEmpty()) incoming else leftover + incoming
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)
        val out = replaceOutputBuffer(frames * 4)
        out.order(ByteOrder.LITTLE_ENDIAN)
        val currentBalance = balance
        val currentMono = monoMode
        var offset = 0
        repeat(frames) {
            val left = readShortLe(joined, offset)
            val right = if (channels == 2) readShortLe(joined, offset + 2) else left
            val frame = ChannelBalanceLogic.processFrame(
                left, right, currentBalance, currentMono,
            )
            out.putShort(frame[0].toShort())
            out.putShort(frame[1].toShort())
            offset += frameBytes
        }
        out.flip()
    }

    override fun onFlush() {
        leftover = ByteArray(0)
    }

    override fun onReset() {
        leftover = ByteArray(0)
        active = false
    }

    private fun readShortLe(bytes: ByteArray, offset: Int): Short =
        ((bytes[offset].toInt() and 0xFF) or
            (bytes[offset + 1].toInt() shl 8)).toShort()
}
