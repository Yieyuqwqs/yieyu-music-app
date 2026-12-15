package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.asBit

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** USB 音频输出设备枚举：AudioManager 管「能不能出声、能力多少」，
 * UsbManager 只补 VID:PID 与产品名不申请 USB 权限、不打开设备——本批不做 UAC 直驱。 */
class UsbDacMonitor(
    context: Context,
    private val onChanged: (UsbDacCapability?, AudioDeviceInfo?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val usbManager =
        appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private var callback: AudioDeviceCallback? = null

    /** 当前选中的 USB 音频输出（多台时取能力最强的一台，规则见 [pickBest]） */
    @Volatile
    var current: UsbDacCapability? = null
        private set

    @Volatile
    var currentInfo: AudioDeviceInfo? = null
        private set

    fun start() {
        refresh()
        callback?.let { return }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refresh()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refresh()
            }
        }
        callback = cb
        runCatching {
            audioManager?.registerAudioDeviceCallback(
                cb,
                Handler(Looper.getMainLooper()),
            )
        }
    }

    fun stop() {
        callback?.let { cb ->
            runCatching { audioManager?.unregisterAudioDeviceCallback(cb) }
        }
        callback = null
    }

    /** 重新枚举；变化才回调（插拔抖动时不反复重建播放管道） */
    fun refresh() {
        val (capability, info) = enumerate()
        val changed = capability != current || info?.id != currentInfo?.id
        current = capability
        currentInfo = info
        changed.takeIf { it }?.let { onChanged(capability, info) }
    }

    private fun enumerate(): Pair<UsbDacCapability?, AudioDeviceInfo?> {
        val manager = audioManager ?: return null to null
        val outputs = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrNull() ?: return null to null
        val usbOutputs = outputs
            .filter { it.type in USB_OUTPUT_TYPES && it.isSink }
            .takeIf { it.isNotEmpty() } ?: return null to null
        val usbDevices = usbAudioDevices()
        val candidates = usbOutputs.map { info -> capabilityOf(info, usbDevices) to info }
        return pickBest(candidates)
    }

    private fun capabilityOf(
        info: AudioDeviceInfo,
        usbDevices: List<UsbDevice>,
    ): UsbDacCapability {
        val productName = info.productName?.toString()?.takeIf { it.isNotBlank() }
        // AudioDeviceInfo 与 UsbDevice 没有公开的对应键，只能按产品名对上；
        // 对不上就不报 VID:PID，宁缺毋错（两台同名 DAC 时取第一台的 ID 仅供参考）
        val matched = usbDevices.firstOrNull { device ->
            val name = runCatching { device.productName }.getOrNull()
            !name.isNullOrBlank() && name == productName
        } ?: usbDevices.singleOrNull()
        val name = productName
            ?: matched?.let { runCatching { it.productName }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            ?: listOf("USB 音频设备", "USB 耳机")[
                (info.type == AudioDeviceInfo.TYPE_USB_HEADSET).asBit()
            ]
        return UsbDacCapability(
            deviceId = info.id,
            name = name,
            isHeadset = info.type == AudioDeviceInfo.TYPE_USB_HEADSET,
            sampleRates = runCatching { info.sampleRates.toList() }.getOrDefault(emptyList()),
            channelCounts = runCatching { info.channelCounts.toList() }
                .getOrDefault(emptyList()),
            pcmBitDepths = bitDepthsOf(info),
            usbIdText = matched?.let {
                "%04x:%04x".format(it.vendorId, it.productId)
            },
        )
    }

    /** encodings → PCM 位深列表（float 不算 PCM 位深，DoP 判定只认 24） */
    private fun bitDepthsOf(info: AudioDeviceInfo): List<Int> {
        val encodings = runCatching { info.encodings.toList() }.getOrDefault(emptyList())
        return encodings.mapNotNull { encoding ->
            when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 16
                // ENCODING_PCM_24BIT_PACKED 是 API 31+ 常量，低版本设备
                // 本来也不会报告它；用数值比对避免低版本类加载问题
                ENCODING_PCM_24BIT_PACKED -> 24
                ENCODING_PCM_32BIT -> 32
                AudioFormat.ENCODING_PCM_8BIT -> 8
                else -> null
            }
        }.distinct().sorted()
    }

    /** 带音频接口（USB class 1）的 USB 设备；读不到返回空，不影响主判定 */
    private fun usbAudioDevices(): List<UsbDevice> {
        val manager = usbManager ?: return emptyList()
        val devices = runCatching { manager.deviceList.values.toList() }
            .getOrDefault(emptyList())
        return devices.filter { device ->
            (0 until device.interfaceCount).any { index ->
                runCatching {
                    device.getInterface(index).interfaceClass ==
                        UsbConstants.USB_CLASS_AUDIO
                }.getOrDefault(false)
            }
        }
    }

    companion object {
        /** AudioFormat.ENCODING_PCM_24BIT_PACKED（API 31+）的数值 */
        const val ENCODING_PCM_24BIT_PACKED = 21

        /** AudioFormat.ENCODING_PCM_32BIT（API 31+）的数值 */
        const val ENCODING_PCM_32BIT = 22

        private val USB_OUTPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            // TYPE_USB_ACCESSORY 是手机作配件的模式，不是 DAC 输出，不算
        )

        /** 多台 USB 音频设备时选哪台：独立 DAC 优先于 USB 耳机，其次报告采样率上限高者，
         * 其次报告位深高者。纯函数（泛型载荷），单测钉住排序口径。 */
        fun <T> pickBest(candidates: List<Pair<UsbDacCapability, T>>): Pair<UsbDacCapability?, T?> {
            val best = candidates.maxWithOrNull(
                compareBy<Pair<UsbDacCapability, T>> { (!it.first.isHeadset).asBit() }
                    .thenBy { it.first.maxSampleRate ?: 0 }
                    .thenBy { it.first.pcmBitDepths.maxOrNull() ?: 0 },
            )
            return best?.let { it.first to it.second } ?: (null to null)
        }

        /** 当前系统版本（DoP 判定用，抽出来方便单测注入） */
        val sdkInt: Int get() = Build.VERSION.SDK_INT
    }
}
