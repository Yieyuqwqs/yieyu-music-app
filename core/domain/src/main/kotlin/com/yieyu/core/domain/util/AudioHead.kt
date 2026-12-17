package com.yieyu.core.domain.util

/** 音频头识别结果：格式名 + 是否真音频头（占位/HTML/JSON 都不算） */
enum class AudioHeadKind(val label: String) {
    FLAC("FLAC"),
    MP3("MP3"),
    OGG("Ogg"),
    M4A("M4A"),
    WAV("WAV"),
    AAC("AAC"),
    APE("APE"),
    DSD("DSD"),
    UNKNOWN("未知"),
    ;

    val isAudio: Boolean get() = this != UNKNOWN
}

/** 按真实格式魔数识别音频头：探活/解析验头/拉流分流共用一份口径。 */
object AudioHeadSniff {

    fun sniffHead(head: ByteArray): AudioHeadKind = when {
        head.startsWithAscii("fLaC") -> AudioHeadKind.FLAC
        head.startsWithAscii("ID3") -> AudioHeadKind.MP3
        head.startsWithAscii("OggS") -> AudioHeadKind.OGG
        head.size >= 8 && head.copyOfRange(4, 8).contentEquals("ftyp".toByteArray()) ->
            AudioHeadKind.M4A
        head.startsWithAscii("RIFF") -> AudioHeadKind.WAV
        head.startsWithAscii("MAC ") -> AudioHeadKind.APE
        head.startsWithAscii("DSD ") || head.startsWithAscii("FRM8") ->
            AudioHeadKind.DSD
        // ADTS 帧同步：12 位同步 + layer 恒 0（与 MP3 帧头区分）
        head.size >= 2 &&
            (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xF6) == 0xF0 -> AudioHeadKind.AAC
        // MP3 帧同步：11 位同步头且层/码率位合法（防随机字节误认）
        head.size >= 2 &&
            (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xE0) == 0xE0 &&
            (head[1].toInt() and 0x06) != 0 -> AudioHeadKind.MP3
        else -> AudioHeadKind.UNKNOWN
    }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean {
        val bytes = prefix.toByteArray(Charsets.US_ASCII)
        return size >= bytes.size &&
            copyOfRange(0, bytes.size).contentEquals(bytes)
    }
}
