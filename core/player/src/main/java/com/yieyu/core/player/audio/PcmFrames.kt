package com.yieyu.core.player.audio

// PCM16 处理器共用骨架：非整帧尾字节拼帧与右声道读取只此一份
internal fun ByteArray.joinLeftover(incoming: ByteArray): ByteArray =
    takeIf { it.isNotEmpty() }?.plus(incoming) ?: incoming

internal fun readShortLe(bytes: ByteArray, offset: Int): Short =
    ((bytes[offset].toInt() and 0xFF) or
        (bytes[offset + 1].toInt() shl 8)).toShort()

internal fun readRightShort(
    bytes: ByteArray,
    offset: Int,
    channels: Int,
    left: Short,
): Short = channels.takeIf { it == 2 }
    ?.let { readShortLe(bytes, offset + 2) } ?: left

internal fun readRightFloat(
    bytes: ByteArray,
    offset: Int,
    channels: Int,
    left: Float,
): Float = channels.takeIf { it == 2 }
    ?.let { readShortLe(bytes, offset + 2).toFloat() } ?: left
