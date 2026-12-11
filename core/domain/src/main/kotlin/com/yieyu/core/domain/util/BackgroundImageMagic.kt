package com.yieyu.core.domain.util

/**
 * 背景图格式魔数判定（纯函数，可主机单测）。
 *
 * 用途：BitmapFactory/ImageDecoder 都解不了时，只要魔数是普通图片格式，
 * 就把原文件直存为背景（渲染侧 Coil 还能再试一次解码），
 * 普通 jpg/png 导入必成功，不因解码器挑食被拒。
 */
object BackgroundImageMagic {

    enum class Format(val extension: String) {
        JPEG("jpg"),
        PNG("png"),
        WEBP("webp"),
        GIF("gif"),
        BMP("bmp"),
        HEIF("heic"),
        AVIF("avif"),
    }

    fun detect(head: ByteArray): Format? {
        if (head.size < 4) return null
        fun byteAt(i: Int) = head[i].toInt() and 0xFF
        return when {
            byteAt(0) == 0xFF && byteAt(1) == 0xD8 && byteAt(2) == 0xFF ->
                Format.JPEG
            head.size >= 8 &&
                byteAt(0) == 0x89 && byteAt(1) == 0x50 &&
                byteAt(2) == 0x4E && byteAt(3) == 0x47 ->
                Format.PNG
            head.size >= 12 &&
                head.decodeAscii(0, 4) == "RIFF" &&
                head.decodeAscii(8, 4) == "WEBP" ->
                Format.WEBP
            head.size >= 6 && head.decodeAscii(0, 3) == "GIF" -> Format.GIF
            byteAt(0) == 0x42 && byteAt(1) == 0x4D -> Format.BMP
            head.size >= 12 && head.decodeAscii(4, 4) == "ftyp" -> {
                val brand = head.decodeAscii(8, 4)
                when {
                    brand.startsWith("hei") || brand.startsWith("mif") ||
                        brand == "hevc" || brand == "heim" -> Format.HEIF
                    brand.startsWith("avif") || brand.startsWith("avis") ->
                        Format.AVIF
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun ByteArray.decodeAscii(offset: Int, length: Int): String {
        if (offset + length > size) return ""
        return String(this, offset, length, Charsets.US_ASCII)
    }
}
