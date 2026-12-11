package com.yieyu.music

import android.content.ContentValues
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.provider.MediaStore
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.nativebridge.AudioRuntimeStats
import com.yieyu.core.nativebridge.NativeAudioBridge

import com.yieyu.core.nativebridge.NativeAudioSession
import com.yieyu.core.nativebridge.NativeVinyl
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 真机自检报告：把"这台手机上到底能不能跑"的证据写成文本，存进下载目录。
 *
 * ## 为什么需要
 * 这台机器没有 adb、没有 logcat、也没有模拟器，唯一的取证窗口是屏幕。
 * 但截图看不了十六进制、看不到多行细节。所以让 App 自己跑一遍检查，
 * 把完整报告落成文件（Download/yieyu-report-*.txt），谁都能读。
 *
 * ## 为什么写下载目录而不是应用私有目录
 * 应用私有目录别的程序读不到（同一个 shell 也不行），而下载目录是共享存储，
 * 用 MediaStore 写入不需要申请存储权限（API 29+）。
 *
 * ALLOW_MEDIASTORE: 这里只用 MediaStore **写一个文本文件到下载目录**，
 * 不查询、不扫描任何媒体文件。红线原本针对的是"把 App 做成媒体扫描器"，
 * 与本用途无关；preflight 认这个标记，其它文件出现 MediaStore 仍然报错。

 *
 * ## 检查项
 * 1. 设备与系统事实（型号、SDK、ABI、CPU 核数、系统音频采样率）
 * 2. .so 是否加载、引擎版本
 * 3. FFT：1kHz 正弦的峰值 bin 是否落在 1kHz 附近
 * 4. 会话：喂一块 PCM，统计峰值/RMS/是否静音、能否出频谱
 * 5. 味精：关闭时逐字节直通？开启时是否真的改了声音？
 * 6. EQ：关闭时逐字节直通？开启时是否真的改了声音？
 */
internal object OnDeviceReport {

    private const val SAMPLE_RATE = 44_100
    private const val CHANNELS = 2

    /** 跑一遍全部检查，返回写出的文件路径（失败抛异常） */
    fun run(context: Context): String {
        val report = buildString { collect(context) }

        val name = "yieyu-report-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        return saveToDownloads(context, name, report)
    }

    private fun StringBuilder.line(label: String, value: Any?) {
        append(label.padEnd(22)).append(": ").append(value).append('\n')
    }

    private fun StringBuilder.collect(context: Context) {

        append("==== 一、设备与系统 ====\n")
        line("型号", Build.MODEL)
        line("品牌/设备", Build.BRAND + " / " + Build.DEVICE)
        line("Android", Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）")
        line("ABI", Build.SUPPORTED_ABIS.joinToString(","))
        line("CPU 核数", Runtime.getRuntime().availableProcessors())
        line("内存上限(MB)", Runtime.getRuntime().maxMemory() / 1024 / 1024)

        append("\n==== 二、原生库 ====\n")
        line("so 是否加载", NativeAudioBridge.isAvailable)
        line("加载错误", NativeAudioBridge.loadError() ?: "-")
        if (NativeAudioBridge.isAvailable) line("引擎版本", NativeAudioBridge.version)
        line("FFT_SIZE", NativeAudioBridge.FFT_SIZE)
        line("BIN_COUNT", NativeAudioBridge.BIN_COUNT)

        append("\n==== 三、FFT ====\n")
        if (NativeAudioBridge.isAvailable) {
            val pcm = ShortArray(NativeAudioBridge.FFT_SIZE) { i ->
                (sin(2.0 * PI * 1000.0 * i / SAMPLE_RATE) * 16000.0).toInt().toShort()
            }
            val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
            val written = NativeAudioBridge.spectrum(pcm, pcm.size, 1, bins)
            var peak = 0
            for (i in bins.indices) if (bins[i] > bins[peak]) peak = i
            val peakHz = if (written > 0 && bins.isNotEmpty()) {
                SAMPLE_RATE.toDouble() / 2.0 / bins.size * (peak + 1)
            } else {
                0.0
            }
            line("写入 bin 数", written)
            line("峰值 bin", peak)
            line("估算峰值频率(Hz)", String.format(Locale.US, "%.0f", peakHz))
            line("判定", if (abs(peakHz - 1000.0) < 200.0) "PASS（接近 1kHz）" else "FAIL（偏离 1kHz）")
        } else {
            append("  跳过：原生库未加载\n")
        }

        append("\n==== 四、音频会话（抽头） ====\n")
        if (NativeAudioBridge.isAvailable) {
            // use{} 保证跑完就关：以前这个会话从不 close，每跑一次自检漏一个原生会话
            NativeAudioSession(SAMPLE_RATE, CHANNELS).use { session ->
                line("会话是否就绪", session.isReady)
                if (session.isReady) {
                    val block = tone(1024)
                    val input = direct(block)
                    val output = ByteBuffer.allocateDirect(block.size).order(ByteOrder.LITTLE_ENDIAN)
                    val stats = session.feed(input, 0, block.size, output, 0, 1f, false)
                    line("feed 结果", if (stats == null) "null（回退）" else "OK")
                    line("峰值(0~1)", stats?.peak)
                    line("RMS(0~1)", stats?.rms)
                    line("是否静音", stats?.silent)
                    val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
                    line("analyze 写入 bin", session.analyze(bins))

                    // 连喂 20 块，看处理耗时是否远小于块时长（这是会不会爆音的关键）
                    repeat(20) {
                        session.feed(direct(block), 0, block.size, null, 0, 1f, false)
                    }
                    session.timing()?.let { timing ->
                        val blockMs = 1024.0 * 1000.0 / SAMPLE_RATE
                        line("块播放时长(ms)", String.format(Locale.US, "%.2f", blockMs))
                        line("处理块数", timing.blocks)
                        line("平均耗时(us)", String.format(Locale.US, "%.1f", timing.avgNs / 1000.0))
                        line("最大耗时(us)", String.format(Locale.US, "%.1f", timing.maxNs / 1000.0))
                        line("预算(us)", String.format(Locale.US, "%.1f", timing.budgetNs / 1000.0))
                        line(
                            "判定",
                            if (timing.overBudget == 0 && timing.maxNs < timing.budgetNs * 2) {
                                "PASS（余量充足）"
                            } else {
                                "注意：overBudget=" + timing.overBudget + "，真机上可能 underrun"
                            },
                        )
                    }

                }
            }
        } else {
            append("  跳过：原生库未加载\n")
        }

        append("\n==== 五、味精（黑胶/胆机） ====\n")
        if (NativeAudioBridge.isAvailable) {
            NativeVinyl(SAMPLE_RATE, CHANNELS).use { vinyl ->
                line("是否就绪", vinyl.isReady)
                val block = tone(2048)
                val off = runThrough(vinyl, block) { it.setFlags(enabled = false) }
                line("关闭=逐字节直通", off.first.contentEquals(block))
                val on = runThrough(vinyl, block) {
                    it.setAmount(0.8f)
                    it.setFlags(enabled = true)
                }
                line("开启=改变了声音", !on.first.contentEquals(block))
                line("开启后峰值", on.second)
            }
        } else {
            append("  跳过：原生库未加载\n")
        }

        append("\n==== 六、31 段均衡 ====\n")
        if (NativeAudioBridge.isAvailable) {
            NativeAudioSession(SAMPLE_RATE, CHANNELS).use { eqSession ->
                line("会话是否就绪", eqSession.isReady)
                if (eqSession.isReady) {
                    val block = tone(2048)
                    eqSession.setEq(enabled = false, bands = 31, gainsDb = FloatArray(31) { 6f })
                    val bypass = feedThrough(eqSession, block)
                    line("关闭=逐字节直通", bypass.contentEquals(block))

                    val gains = FloatArray(31) { 8f }
                    eqSession.setEq(enabled = true, bands = 31, gainsDb = gains)
                    val boosted = feedThrough(eqSession, block)
                    line("开启=改变了声音", !boosted.contentEquals(block))
                    line("EQ 状态", eqSession.isEqEnabled)

                    // 卷积诊断：开了混响却听不出效果时，这四个数直接指出断在哪
                    eqSession.setReverb(preset = 3, wet = 0.6f)
                    val dbg = eqSession.convDebug()
                    line("卷积·就绪/启用", dbg[0].toString() + " / " + dbg[1])
                    line("卷积·分区数", dbg[2])
                    line("卷积·已处理块数", dbg[3])
                    line("卷积·最近湿声峰值", dbg[4])
                    eqSession.setReverb(preset = 0, wet = 0f)


                    // 环绕：三种模式各跑一遍，确认"开了真的改了样本"
                    val modes = listOf(1 to "声场", 2 to "沉浸", 3 to "旋转")
                    for ((mode, name) in modes) {
                        eqSession.setEq(enabled = false, bands = 31, gainsDb = FloatArray(31))
                        eqSession.setSurround(mode, 1f, 0.3f)
                        val changed = !feedThrough(eqSession, block).contentEquals(block)
                        line("环绕·$name", if (changed) "生效" else "未改变（可疑）")
                    }
                    eqSession.setSurround(0, 0f, 0.12f)

                }
            }
        } else {
            append("  跳过：原生库未加载\n")
        }

        append("\n==== 七、真实播放链路（不是模块自测） ====\n")
        line("queueInput 调用次数", AudioRuntimeStats.queueCalls.get())
        line("送出字节数", AudioRuntimeStats.bytesTotal.get())
        line("最后一块字节", AudioRuntimeStats.lastBlockBytes)
        line("抽头是否配置", AudioRuntimeStats.configured)
        line("抽头是否就绪", AudioRuntimeStats.tapReady)
        line("采样率/声道", AudioRuntimeStats.sampleRate.toString() + " / " + AudioRuntimeStats.channels)
        line("熔断状态", if (AudioRuntimeStats.broken) "BROKEN（" + AudioRuntimeStats.lastError + "）" else "正常")
        line("最近耗时(us)", AudioRuntimeStats.lastNs / 1000)
        line("最大耗时(us)", AudioRuntimeStats.maxNs / 1000)
        line("预算(us)", AudioRuntimeStats.budgetNs / 1000)
        line("超预算次数", AudioRuntimeStats.overBudget)
        append(
            "判定              : " +
                when {
                    AudioRuntimeStats.queueCalls.get() == 0L ->
                        "未播放过（链路未验证）—— 先放一首歌再跑本自检"
                    AudioRuntimeStats.broken -> "FAIL（抽头熔断过）"
                    AudioRuntimeStats.overBudget > 0 -> "注意（有块超预算，真机可能 underrun）"
                    else -> "PASS（播放链路真的在跑，且耗时有余量）"
                } + "\n",
        )

        append("\n==== 七之二、播放黑匣子（出事前后 12 秒） ====\n")
        // 这一节回答的是"那一刻播放器在干什么"——截图只能抓到一眼，黑匣子给整段轨迹。
        append(com.yieyu.core.player.PlaybackProbe.render())
        append("\n")

        append("\n==== 八、系统音频输出 ====\n")


        runCatching {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            line("系统采样率", audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "-")
            line("每缓冲帧数", audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "-")
        }.onFailure { line("读取失败", it.message) }

        append("\n==== 结束 ====\n")
    }

    private fun tone(frames: Int): ByteArray {
        val shorts = ShortArray(frames * CHANNELS)
        for (i in 0 until frames) {
            val v = (sin(2.0 * PI * 440.0 * i / SAMPLE_RATE) * 12000.0).toInt().toShort()
            for (c in 0 until CHANNELS) shorts[i * CHANNELS + c] = v
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun direct(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    private fun runThrough(
        vinyl: NativeVinyl,
        block: ByteArray,
        configure: (NativeVinyl) -> Unit,
    ): Pair<ByteArray, Int> {
        vinyl.reset()
        configure(vinyl)
        val output = ByteBuffer.allocateDirect(block.size).order(ByteOrder.LITTLE_ENDIAN)
        vinyl.process(direct(block), output, block.size / 2)
        val result = ByteArray(block.size)
        output.position(0)
        output.get(result)
        var peak = 0
        for (b in 0 until result.size step 2) {
            val v = abs(((result[b].toInt() and 0xFF) or (result[b + 1].toInt() shl 8)).toShort().toInt())
            if (v > peak) peak = v
        }
        return result to peak
    }

    private fun feedThrough(session: NativeAudioSession, block: ByteArray): ByteArray {
        val output = ByteBuffer.allocateDirect(block.size).order(ByteOrder.LITTLE_ENDIAN)
        session.feed(direct(block), 0, block.size, output, 0, 1f, false)
        val result = ByteArray(block.size)
        output.position(0)
        output.get(result)
        return result
    }

    private fun saveToDownloads(context: Context, name: String, content: String): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, HttpDefaults.MIME_TEXT_PLAIN)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法在下载目录创建文件")
        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException(DownloadRepository.MSG_CANNOT_WRITE_DOWNLOAD_DIR)
            stream.use { it.write(content.toByteArray()) }
        } catch (e: Exception) {
            // 写失败把刚建的空文件删掉，不在下载目录留垃圾
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return "Download/" + name
    }
}
